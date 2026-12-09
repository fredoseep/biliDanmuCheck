package io.github.fredoseep.bilidanmucheck;

import android.app.AndroidAppHelper;
import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 端侧用户画像与会员意愿/流失预测被动追踪器（仅记录日志，不主动发起或修改预测）。
 * 覆盖四条链路：
 * 1. 大会员签约流失预测：OgvVipContractLostPredictTFClient（vip-contract-model.tflite -> 计算解约概率并上报）
 * 2. 实时行为流失预测：OgvVipCancelPredictTFClient（vip-model.tflite -> 监听实时埋点流计算流失概率）
 * 3. 番剧开通预测：OgvOpenMembershipPredictTFClient（非大会员 -> 计算开通意愿并上报）
 * 4. 网页大会员预测：VipOpenMembershipPredictTFClient（H5 JSB globalVip.mobilePredict -> 返回分档暗号）
 */
public final class VipPredictTrace {
    private static final String TAG = "VipPredictTrace";
    private static final String VIP = "com.bilibili.tensorflow.model.mem.VipOpenMembershipPredictTFClient";
    private static final String OGV = "com.bilibili.tensorflow.model.mem.OgvOpenMembershipPredictTFClient";
    private static final String LOST = "com.bilibili.tensorflow.model.OgvVipContractLostPredictTFClient";
    private static final String CANCEL = "com.bilibili.tensorflow.model.OgvVipCancelPredictTFClient";
    private static final String EXTRA = "VipPredictTrace.state";
    private static final long MAX_FILE_BYTES = 8L * 1024 * 1024;

    private static final AtomicLong IDS = new AtomicLong();
    private static final AtomicLong DROPPED = new AtomicLong();
    private static final AtomicBoolean HEADER_WRITTEN = new AtomicBoolean(false);
    private static final AtomicBoolean RETROFIT_PROXY_HOOKED = new AtomicBoolean(false);
    private static final ThreadLocal<Trace> CURRENT = new ThreadLocal<>();
    private static final Map<Object, Trace> LINKS = Collections.synchronizedMap(new WeakHashMap<Object, Trace>());
    private static final Map<Object, Map<String, Trace>> CALLBACKS = new WeakHashMap<>();
    private static final Set<Member> DYNAMIC_HOOKS = new HashSet<>();
    private static final Set<Class<?>> LOGGER_CLASSES = new HashSet<>();
    private static final Set<ClassLoader> LOADERS = Collections.newSetFromMap(new WeakHashMap<ClassLoader, Boolean>());
    private static final ArrayDeque<String> EARLY = new ArrayDeque<>();
    private static final Object FILE_LOCK = new Object();

    private static volatile File logFile;
    private static volatile String processName = "unknown";
    private static volatile boolean attachHooked;

    private static final ThreadPoolExecutor WRITER = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<Runnable>(2048),
            runnable -> {
                Thread t = new Thread(runnable, "vip-predict-trace-writer");
                t.setDaemon(true);
                return t;
            }, (runnable, executor) -> DROPPED.incrementAndGet());

    private VipPredictTrace() {}

    public static void hook(ClassLoader classLoader, DexKitHelper helper) {
        synchronized (LOADERS) {
            if (!LOADERS.add(classLoader)) return;
        }
        installContext();
        logcatOnly("安装追踪器 loader=" + classLoader.getClass().getSimpleName()
                + " model=" + Build.MODEL + " Android=" + Build.VERSION.RELEASE);

        // 1. JSB 网页入口
        watch(classLoader, "com.bilibili.common.webview.js.JsbDynamicHandler", "invokeNative", "JSB_DISPATCH");
        watch(classLoader, "com.bilibili.tensorflow.jsb.TfLiteModelService", "execute", "JSB_EXECUTE");
        hookServiceConstructors(classLoader);

        // 2. DexKit 解析到的业务目标（VIP / OGV / LOST / CANCEL / 模型加载 / 本地写入 / 远端API）
        installResolvedTargets(classLoader, helper);

        // 3. TFLite 原生推理入口（仅在活跃追踪链路中记录输入向量与输出概率）
        hookTFLiteInterpreter(classLoader);

        // 4. 埋点上报（Neurons.trackT / Neurons.report，仅过滤四条预测链路的事件）
        hookNeuronsTelemetry(classLoader);

        // 5. 业务日志与错误（KLog.i / KLog.e，仅过滤预测相关 tag）
        hookBusinessLogs(classLoader);

        // 6. SuspendLambda 协程体追踪（invokeSuspend）
        String[] coroutines = {
                LOST + "$startContractLostPredict$1",
                LOST + "$collectLogDataAndPredict$2$1$1",
                CANCEL + "$start$1",
                OGV + "$startOpenMembershipPredict$1",
                VIP + "$startOpenMembershipPredict$2",
                VIP + "$prepareModelAndPredict$remoteVipData$1"
        };
        for (String name : coroutines) hookCoroutine(classLoader, name, "invokeSuspend");

        // 7. FlowCollector 协程接收器追踪（emit，用于跨 StateFlow/Flow 保持 Trace 上下文）
        String[] flowCollectors = {
                LOST + "$collectLogDataAndPredict$2$1",
                CANCEL + "$collectLogDataAndPredict$2",
                CANCEL + "$collectLogDataAndPredict$2$a",
                OGV + "$requestVipDataAndPredict$2"
        };
        for (String name : flowCollectors) hookCoroutine(classLoader, name, "emit");

        logcatOnly("追踪器安装完成（仅记录有效画像/预测事件，空启动不写日志文件）");
    }

    private static void installResolvedTargets(ClassLoader loader, DexKitHelper helper) {
        if (helper == null || helper.VIP_TRACE_TARGETS == null || helper.VIP_TRACE_TARGETS.isEmpty()) {
            logFile(null, "安装告警", "DexKit VIP_TRACE_TARGETS 为空，请检查缓存或重新扫描");
            return;
        }
        Set<Method> installed = new HashSet<>();
        for (String target : helper.VIP_TRACE_TARGETS.split("\n")) {
            String[] parts = target.split("#", 3);
            if (parts.length != 3) continue;
            try {
                // 使用 Class.forName(..., false, loader) 避免在宿主初始化前提前触发 <clinit>
                Class<?> type = Class.forName(parts[0], false, loader);
                for (Method method : type.getDeclaredMethods()) {
                    if (!method.getName().equals(parts[1]) || method.isBridge() || method.isSynthetic()
                            || Modifier.isAbstract(method.getModifiers())
                            || !installed.add(method)) continue;

                    String stage = classifyMethodStage(parts[2], method);
                    if (stage == null) continue;

                    XposedBridge.hookMethod(method, observer(stage));
                    logcatOnly("HOOK_OK " + stage + " -> " + method);
                }
            } catch (Throwable error) {
                logFile(null, "Hook失败", target + " " + error.getClass().getSimpleName() + ": " + error.getMessage());
            }
        }
        logcatOnly("DexKit 目标安装数=" + installed.size());
    }

    /**
     * 将混淆方法签名直接映射为可读语义阶段，跳过无意义的重复入口。
     */
    private static String classifyMethodStage(String group, Method method) {
        Class<?>[] params = method.getParameterTypes();
        String name = method.getName();

        if ("JSB_METHOD".equals(group) && "execute".equals(name) && params.length >= 2) {
            return null; // 已由稳定入口 JSB_EXECUTE Hook
        }
        if ("VIP_METHOD".equals(group)) {
            if (params.length == 2 && List.class.isAssignableFrom(params[0]) && ByteBuffer.class.isAssignableFrom(params[1])) {
                return "VIP_INFERENCE";
            }
            if (params.length == 1 && params[0].getName().endsWith("TfRemoteData")) {
                return "VIP_REMOTE_PARSE";
            }
            return "VIP_METHOD:" + name;
        }
        if ("OGV_METHOD".equals(group)) {
            if (params.length == 2 && List.class.isAssignableFrom(params[0]) && ByteBuffer.class.isAssignableFrom(params[1])) {
                return "OGV_INFERENCE";
            }
            if (params.length == 1 && params[0].getName().endsWith("TfRemoteData")) {
                return "OGV_REMOTE_PARSE";
            }
            if (params.length == 4 && params[0] == long.class && params[1] == long.class && params[2] == String.class) {
                return "OGV_LOCAL_QUERY";
            }
            if (params.length == 0 && method.getReturnType() == void.class) {
                return "OGV_ENTRY";
            }
            if (params.length == 0 && method.getReturnType() == boolean.class) {
                return "OGV_GATE";
            }
            return "OGV_METHOD:" + name;
        }
        if ("LOST_METHOD".equals(group)) {
            if (params.length == 2 && params[1].getName().endsWith("TfRemoteData")) {
                return "LOST_REMOTE_PARSE";
            }
            if (params.length == 0 && method.getReturnType() == void.class) {
                return "LOST_ENTRY";
            }
            return "LOST_METHOD:" + name;
        }
        if ("CANCEL_METHOD".equals(group)) {
            if (params.length == 0 && method.getReturnType() == void.class) {
                return "CANCEL_ENTRY";
            }
            return "CANCEL_METHOD:" + name;
        }
        if ("LOCAL_EVENT_WRITE".equals(group)) {
            return "LOCAL_EVENT_WRITE";
        }
        return group + ":" + name;
    }

    private static final class Trace {
        final long id = IDS.incrementAndGet();
        final long started = SystemClock.elapsedRealtime();
        final String label;
        Trace(String label) { this.label = label; }
    }

    private static final class State {
        final Trace trace;
        final Trace previous;
        final long started = SystemClock.elapsedRealtime();
        State(Trace trace, Trace previous) { this.trace = trace; this.previous = previous; }
    }

    private static void watch(ClassLoader loader, String cls, String name, String stage) {
        try {
            Class<?> c = Class.forName(cls, false, loader);
            Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(c, name, observer(stage));
            logcatOnly((hooks.isEmpty() ? "HOOK_MISSING " : "HOOK_OK ") + cls + "#" + name + " count=" + hooks.size());
        } catch (Throwable e) {
            logFile(null, "Hook失败", cls + "#" + name + " " + e);
        }
    }

    private static XC_MethodHook observer(final String stage) {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                Trace previous = CURRENT.get();
                try {
                    Trace t = findTrace(p);

                    // 1. 过滤不相关调用，仅在对应业务链路起点创建新 Trace
                    if ("JSB_DISPATCH".equals(stage)) {
                        if (p.args.length < 1 || !"globalVip.mobilePredict".equals(p.args[0])) return;
                        t = new Trace("网页大会员预测");
                    } else if ("JSB_EXECUTE".equals(stage)) {
                        boolean resume = p.args.length >= 2 && p.args[0] == null && p.args[1] == null;
                        if (resume) return; // 跳过协程恢复空调用
                        if (t == null) t = new Trace("网页大会员预测");
                    } else if ("LOST_ENTRY".equals(stage) || stage.startsWith("LOST_METHOD:") || "LOST_REMOTE_PARSE".equals(stage)
                            || "CO:OgvVipContractLostPredictTFClient$collectLogDataAndPredict$2$1".equals(stage)
                            || "CO:OgvVipContractLostPredictTFClient$collectLogDataAndPredict$2$1$1".equals(stage)) {
                        if (t == null) t = new Trace("大会员流失预测");
                    } else if ("CANCEL_ENTRY".equals(stage) || stage.startsWith("CANCEL_METHOD:")
                            || "CO:OgvVipCancelPredictTFClient$start$1".equals(stage)
                            || "CO:OgvVipCancelPredictTFClient$collectLogDataAndPredict$2".equals(stage)
                            || "CO:OgvVipCancelPredictTFClient$collectLogDataAndPredict$2$a".equals(stage)) {
                        if (t == null) t = new Trace("实时行为流失预测");
                    } else if ("OGV_ENTRY".equals(stage) || "OGV_GATE".equals(stage) || "OGV_INFERENCE".equals(stage)
                            || "OGV_REMOTE_PARSE".equals(stage) || "OGV_LOCAL_QUERY".equals(stage) || stage.startsWith("OGV_METHOD:")
                            || "CO:OgvOpenMembershipPredictTFClient$requestVipDataAndPredict$2".equals(stage)) {
                        if (t == null) t = new Trace("番剧开通预测");
                    } else if ("VIP_INFERENCE".equals(stage) || "VIP_REMOTE_PARSE".equals(stage) || stage.startsWith("VIP_METHOD:")) {
                        if (t == null) t = new Trace("网页大会员预测");
                    } else if ("LOCAL_EVENT_WRITE".equals(stage)) {
                        if (t == null) t = new Trace("本地行为采集");
                    } else if (stage.startsWith("REMOTE_API:")) {
                        if (t == null) t = new Trace("大会员画像接口");
                        // 懒挂载 Retrofit 代理：此时宿主已安全完成 com.bilibili.tensorflow.data.api.a 的静态初始化
                        hookRetrofitServiceLazily(p.method.getDeclaringClass());
                    } else if (t == null) {
                        return;
                    }

                    State state = new State(t, previous);
                    p.setObjectExtra(EXTRA, state);
                    setCurrent(t);
                    linkContinuationArgs(p.args, t);

                    // 2. 跳过协程恢复噪声（label < 0），保留有意义的参数记录
                    if (isCoroutineResumeArgs(p.args)) return;

                    if ("JSB_DISPATCH".equals(stage)) {
                        logFile(t, "网页JSB触发", "方法=globalVip.mobilePredict 参数=" + value(p.args));
                    } else if ("JSB_EXECUTE".equals(stage)) {
                        Object bridge = findBridge(p.thisObject);
                        hookCallbackClass(bridge);
                        String callback = String.valueOf(p.args[1]);
                        if (p.args[1] != null) {
                            synchronized (CALLBACKS) {
                                Map<String, Trace> m = CALLBACKS.get(bridge);
                                if (m == null) { m = new HashMap<>(); CALLBACKS.put(bridge, m); }
                                if (m.size() > 128) m.clear();
                                m.put(callback, t);
                            }
                        }
                        logFile(t, "执行网页预测", "callbackId=" + callback + " 入参=" + value(p.args[0]));
                        capturePage(bridge, t);
                    } else if ("LOST_ENTRY".equals(stage)) {
                        logFile(t, "入口触发", "开始检查大会员签约/流失预测条件 (OgvVipContractLostPredictTFClient)");
                    } else if ("CANCEL_ENTRY".equals(stage)) {
                        logFile(t, "入口触发", "启动实时行为序列流失预测监听 (OgvVipCancelPredictTFClient)");
                    } else if ("OGV_ENTRY".equals(stage)) {
                        logFile(t, "入口触发", "开始检查番剧开通预测条件 (OgvOpenMembershipPredictTFClient)");
                    } else if ("LOCAL_EVENT_WRITE".equals(stage)) {
                        if (p.args.length >= 2 && p.args[0] instanceof Number && p.args[1] instanceof Number) {
                            int epStatus = ((Number) p.args[0]).intValue();
                            long duration = ((Number) p.args[1]).longValue();
                            String kind = epStatus >= 6 ? "付费/大会员剧集(同时记入pay_play_time)" : "普通剧集";
                            logFile(t, "记录番剧时长", "状态码=" + epStatus + "[" + kind + "] 时长=" + duration);
                        } else {
                            logFile(t, "记录本地行为", "参数=" + value(p.args));
                        }
                    } else if ("LOST_REMOTE_PARSE".equals(stage) || "OGV_REMOTE_PARSE".equals(stage) || "VIP_REMOTE_PARSE".equals(stage)) {
                        Object remote = "LOST_REMOTE_PARSE".equals(stage) && p.args.length > 1 ? p.args[1] : p.args[0];
                        logFile(t, "收到远端画像", "TfRemoteData=" + value(remote));
                    } else if ("OGV_INFERENCE".equals(stage) || "VIP_INFERENCE".equals(stage)) {
                        ByteBuffer b = p.args.length > 1 && p.args[1] instanceof ByteBuffer ? (ByteBuffer) p.args[1] : null;
                        int count = p.args[0] instanceof List ? ((List<?>) p.args[0]).size() : -1;
                        logFile(t, "模型推理开始", "特征维数=" + count
                                + " 模型大小=" + (b == null ? "?" : (b.capacity() / 1024) + "KB")
                                + " 特征向量=" + value(p.args[0]));
                    } else if ("CO:OgvVipContractLostPredictTFClient$collectLogDataAndPredict$2$1$1".equals(stage)) {
                        Object list = field(p.thisObject, "$vipRemoteDataList");
                        Object orderType = field(p.thisObject, "$orderType");
                        if (list instanceof List) {
                            logFile(t, "流失模型推理开始", "orderType=" + orderType
                                    + " 特征维数=" + ((List<?>) list).size()
                                    + " 特征向量=" + value(list));
                        }
                    } else if ("CO:OgvVipCancelPredictTFClient$collectLogDataAndPredict$2$a".equals(stage)) {
                        if (p.args != null && p.args.length > 0 && p.args[0] instanceof List) {
                            List<?> steps = (List<?>) p.args[0];
                            logFile(t, "实时行为推理开始", "事件序列长度=" + steps.size() + " steps=" + value(steps));
                        }
                    }
                } catch (Throwable e) {
                    logFile(previous, "追踪异常", stage + " before: " + e);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                State s = (State) p.getObjectExtra(EXTRA);
                if (s == null) return;
                try {
                    long costMs = SystemClock.elapsedRealtime() - s.started;
                    Object res = p.getResult();
                    if (p.hasThrowable()) {
                        logFile(s.trace, "执行异常", stage + " 耗时=" + costMs + "ms 异常=" + p.getThrowable());
                        return;
                    }
                    // 跳过协程挂起中间返回值，避免刷屏
                    if (isCoroutineSuspended(res)) return;

                    if ("OGV_GATE".equals(stage)) {
                        boolean pass = Boolean.TRUE.equals(res);
                        logFile(s.trace, "环境门禁", "结果=" + (pass ? "通过" : "拦截(开关关闭或设备受限)"));
                    } else if ("OGV_LOCAL_QUERY".equals(stage)) {
                        if (p.args.length >= 3 && p.args[2] != null) {
                            long startMs = ((Number) p.args[0]).longValue();
                            long endMs = ((Number) p.args[1]).longValue();
                            String eventId = String.valueOf(p.args[2]);
                            logFile(s.trace, "查询本地行为", "事件=" + eventId
                                    + " 窗口=" + formatShortTime(startMs) + "~" + formatShortTime(endMs)
                                    + " 累计值=" + res);
                        }
                    } else if ("LOST_REMOTE_PARSE".equals(stage) || "OGV_REMOTE_PARSE".equals(stage) || "VIP_REMOTE_PARSE".equals(stage)) {
                        int dim = res instanceof List ? ((List<?>) res).size() : -1;
                        logFile(s.trace, "远端特征编码完成", "维数=" + dim + " 编码结果=" + value(res));
                    } else if ("OGV_INFERENCE".equals(stage) || "VIP_INFERENCE".equals(stage)) {
                        logFile(s.trace, "模型推理结果", "预测概率=" + res + " 耗时=" + costMs + "ms");
                    } else if (stage.startsWith("MODEL_METHOD:")
                            || stage.startsWith("LOST_MODEL_METHOD:")
                            || stage.startsWith("CANCEL_MODEL_METHOD:")) {
                        Class<?> c = p.method.getDeclaringClass();
                        Object modelFile = findFirstFileField(c);
                        Object ver = field(c, "e");
                        if (modelFile != null) {
                            logFile(s.trace, "模型文件就绪", "版本=" + value(ver) + " 文件=" + fileInfo(modelFile));
                        }
                    } else if ("CO:OgvOpenMembershipPredictTFClient$startOpenMembershipPredict$1".equals(stage)) {
                        Object running = field(p.method.getDeclaringClass().getClassLoader(), OGV, "f");
                        if (Boolean.FALSE.equals(running)) {
                            logFile(s.trace, "流程提前结束", "未进入推理（通常因当前已是有效大会员或开关未满足）");
                        }
                    }
                } catch (Throwable e) {
                    logFile(s.trace, "追踪异常", stage + " after: " + e);
                } finally {
                    setCurrent(s.previous);
                }
            }
        };
    }

    /**
     * Hook TFLite Interpreter.run(Object, Object)，在活跃的 VIP/OGV/LOST/CANCEL 追踪上下文中捕获最终输入与输出概率。
     */
    private static void hookTFLiteInterpreter(ClassLoader loader) {
        try {
            Class<?> interpreterClass = Class.forName("org.tensorflow.lite.Interpreter", false, loader);
            XposedBridge.hookAllMethods(interpreterClass, "run", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    Trace t = CURRENT.get();
                    if (t == null) return;
                    p.setObjectExtra(EXTRA, SystemClock.elapsedRealtime());
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Trace t = CURRENT.get();
                    Object startedObj = p.getObjectExtra(EXTRA);
                    if (t == null || !(startedObj instanceof Long)) return;
                    long costMs = SystemClock.elapsedRealtime() - (Long) startedObj;
                    if (p.hasThrowable()) {
                        logFile(t, "TFLite推理异常", "耗时=" + costMs + "ms 异常=" + p.getThrowable());
                        return;
                    }
                    String score = extractOutputScore(p.args.length > 1 ? p.args[1] : null);
                    String inputDesc = describeInputTensor(p.args.length > 0 ? p.args[0] : null);
                    logFile(t, "TFLite推理完成", "输出概率=" + score + " 耗时=" + costMs + "ms 输入=" + inputDesc);
                }
            });
            logcatOnly("HOOK_OK Interpreter#run");
        } catch (Throwable e) {
            logcatOnly("HOOK_SKIP Interpreter#run: " + e);
        }
    }

    /**
     * 懒加载 Hook TfRemoteDataService 对应的 Retrofit 代理（仅在宿主已调用 REMOTE_API 后触发，
     * 避免在 Application 初始化前读取静态字段导致 ExceptionInInitializerError）。
     */
    private static void hookRetrofitServiceLazily(Class<?> holderClass) {
        if (!RETROFIT_PROXY_HOOKED.compareAndSet(false, true)) return;
        try {
            for (Field f : holderClass.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) continue;
                if (!"com.bilibili.tensorflow.data.api.TfRemoteDataService".equals(f.getType().getName())) continue;
                f.setAccessible(true);
                Object service = f.get(null);
                if (service == null || !Proxy.isProxyClass(service.getClass())) continue;
                InvocationHandler handler = Proxy.getInvocationHandler(service);
                if (handler == null) continue;
                Method invokeMethod = handler.getClass().getMethod("invoke", Object.class, Method.class, Object[].class);
                synchronized (DYNAMIC_HOOKS) {
                    if (!DYNAMIC_HOOKS.add(invokeMethod)) return;
                    XposedBridge.hookMethod(invokeMethod, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                if (p.args.length < 3 || !(p.args[1] instanceof Method)) return;
                                Method m = (Method) p.args[1];
                                String mName = m.getName();
                                if (!"updateVipLossProbability".equals(mName) && !"getTfVipInfo".equals(mName)) return;
                                Object[] callArgs = p.args[2] instanceof Object[] ? (Object[]) p.args[2] : null;
                                Trace t = CURRENT.get();
                                if (t == null) t = new Trace("大会员画像接口");
                                if ("updateVipLossProbability".equals(mName)) {
                                    Object probs = (callArgs != null && callArgs.length > 0) ? callArgs[0] : "null";
                                    logFile(t, "上报解约概率", "POST x/vip/user/unsign_probability/hand probs=" + value(probs));
                                } else {
                                    Object mid = (callArgs != null && callArgs.length > 0) ? callArgs[0] : "null";
                                    logFile(t, "请求远端画像", "GET /pgc/vipinfo/get mid=" + value(mid));
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                }
                logcatOnly("HOOK_OK Retrofit Proxy (lazy) -> " + handler.getClass().getName());
                return;
            }
            RETROFIT_PROXY_HOOKED.set(false);
        } catch (Throwable e) {
            RETROFIT_PROXY_HOOKED.set(false);
            logcatOnly("HOOK_SKIP Retrofit Proxy (lazy): " + e);
        }
    }

    /**
     * Hook Neurons 埋点，仅捕获四条预测链路相关的上报事件。
     */
    private static void hookNeuronsTelemetry(ClassLoader loader) {
        try {
            Class<?> neurons = Class.forName("com.bilibili.lib.neuron.api.Neurons", false, loader);
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        String eventId = null;
                        Object payload = null;
                        if (p.args != null) {
                            for (Object arg : p.args) {
                                if (arg instanceof String && isPredictTelemetryEvent((String) arg)) {
                                    eventId = (String) arg;
                                } else if (arg instanceof Map) {
                                    payload = arg;
                                }
                            }
                        }
                        if (eventId != null) {
                            Trace t = CURRENT.get();
                            logFile(t, "埋点上报", "事件=" + eventId + " 数据=" + value(payload));
                        }
                    } catch (Throwable ignored) {}
                }
            };
            XposedBridge.hookAllMethods(neurons, "trackT", hook);
            XposedBridge.hookAllMethods(neurons, "report", hook);
            logcatOnly("HOOK_OK Neurons telemetry");
        } catch (Throwable e) {
            logcatOnly("HOOK_SKIP Neurons: " + e);
        }
    }

    private static boolean isPredictTelemetryEvent(String eventId) {
        return "ogv.contract_lose.predict".equals(eventId)
                || "ogv.vip-lose.predict".equals(eventId)
                || "ogv.open_membership.predict".equals(eventId)
                || "vip.user_save.forecast.other".equals(eventId);
    }

    private static void hookCoroutine(ClassLoader loader, String name, String methodName) {
        try {
            Class<?> c = Class.forName(name, false, loader);
            XposedBridge.hookAllConstructors(c, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Trace t = findTrace(p);
                        if (t != null) LINKS.put(p.thisObject, t);
                    } catch (Throwable ignored) {}
                }
            });
            String shortName = name.substring(name.lastIndexOf('.') + 1);
            Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(c, methodName, observer("CO:" + shortName));
            logcatOnly((hooks.isEmpty() ? "HOOK_MISSING " : "HOOK_OK ") + name + "#" + methodName);
        } catch (Throwable e) {
            logcatOnly("HOOK_SKIP coroutine " + name + ": " + e);
        }
    }

    private static Object findBridge(Object service) {
        if (service == null) return null;
        for (Class<?> type = service.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field candidate : type.getDeclaredFields()) {
                if (Modifier.isStatic(candidate.getModifiers()) || candidate.getType().isPrimitive()) continue;
                try {
                    candidate.setAccessible(true);
                    Object value = candidate.get(service);
                    if (value == null) continue;
                    for (Method method : value.getClass().getMethods()) {
                        if ("callbackToJs".equals(method.getName()) && method.getParameterTypes().length == 1
                                && method.getParameterTypes()[0] == Object[].class) return value;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static void hookServiceConstructors(ClassLoader loader) {
        try {
            Class<?> c = Class.forName("com.bilibili.tensorflow.jsb.TfLiteModelService", false, loader);
            XposedBridge.hookAllConstructors(c, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        hookCallbackClass(findBridge(p.thisObject));
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable e) {
            logcatOnly("HOOK_SKIP TfLiteModelService constructor: " + e);
        }
    }

    private static void hookCallbackClass(Object bridge) {
        if (bridge == null) return;
        for (Class<?> c = bridge.getClass(); c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!"callbackToJs".equals(m.getName()) || m.getParameterTypes().length != 1
                        || m.getParameterTypes()[0] != Object[].class) continue;
                synchronized (DYNAMIC_HOOKS) {
                    if (!DYNAMIC_HOOKS.add(m)) continue;
                    try {
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam p) {
                                try {
                                    Object[] args = (Object[]) p.args[0];
                                    if (args == null || args.length == 0) return;
                                    Trace t = null;
                                    synchronized (CALLBACKS) {
                                        Map<String, Trace> map = CALLBACKS.get(p.thisObject);
                                        if (map != null) t = map.remove(String.valueOf(args[0]));
                                    }
                                    if (t != null) {
                                        String raw = value(args);
                                        String hint = decodeVipCodeHint(raw);
                                        logFile(t, "回传网页结果", "args=" + raw + (hint.isEmpty() ? "" : " " + hint));
                                    }
                                } catch (Throwable ignored) {}
                            }
                        });
                    } catch (Throwable e) {
                        DYNAMIC_HOOKS.remove(m);
                    }
                }
            }
        }
    }

    private static String decodeVipCodeHint(String raw) {
        if (raw == null) return "";
        if (raw.contains("\"bb\"")) return "(分档含义: 概率 0.0~0.1)";
        if (raw.contains("\"cc\"")) return "(分档含义: 概率 0.1~0.2)";
        if (raw.contains("\"ee\"")) return "(分档含义: 概率 0.2~0.3)";
        if (raw.contains("\"ff\"")) return "(分档含义: 概率 0.3~0.4)";
        if (raw.contains("\"aa\"")) return "(分档含义: 概率 0.4~0.5)";
        if (raw.contains("\"hh\"")) return "(分档含义: 概率 0.5~0.6)";
        if (raw.contains("\"ss\"")) return "(分档含义: 概率 0.6~0.7)";
        if (raw.contains("\"zz\"")) return "(分档含义: 概率 0.7~0.8)";
        if (raw.contains("\"nn\"")) return "(分档含义: 概率 0.8~0.9)";
        if (raw.contains("\"mm\"")) return "(分档含义: 概率 >=0.9)";
        if (raw.contains("\"00\"")) return "(分档含义: 预测失败/超时)";
        return "";
    }

    private static void hookBusinessLogs(ClassLoader loader) {
        try {
            Class<?> c = Class.forName("kntr.base.log.KLog_androidKt", false, loader);
            XposedBridge.hookAllMethods(c, "getKLog", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object logger = p.getResult();
                        if (logger == null) return;
                        synchronized (LOGGER_CLASSES) {
                            if (!LOGGER_CLASSES.add(logger.getClass())) return;
                        }
                        for (Class<?> k = logger.getClass(); k != null; k = k.getSuperclass()) {
                            for (Method m : k.getDeclaredMethods()) {
                                String mn = m.getName();
                                if ((!"e".equals(mn) && !"i".equals(mn))
                                        || m.getParameterTypes().length < 2
                                        || m.getParameterTypes()[0] != String.class) continue;
                                synchronized (DYNAMIC_HOOKS) {
                                    if (!DYNAMIC_HOOKS.add(m)) continue;
                                    final boolean isError = "e".equals(mn);
                                    try {
                                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                                            @Override
                                            protected void beforeHookedMethod(MethodHookParam q) {
                                                try {
                                                    String tag = String.valueOf(q.args[0]);
                                                    if (isPredictLogTag(tag)) {
                                                        logFile(CURRENT.get(), isError ? "业务报错" : "业务日志",
                                                                "[" + tag + "] " + value(q.args[1]));
                                                    }
                                                } catch (Throwable ignored) {}
                                            }
                                        });
                                    } catch (Throwable e) {
                                        DYNAMIC_HOOKS.remove(m);
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable e) {
            logcatOnly("HOOK_SKIP KLog: " + e);
        }
    }

    private static boolean isPredictLogTag(String tag) {
        return tag.contains("OgvVipContractLostPredict")
                || tag.contains("OgvVipPredict")
                || tag.contains("TFVipModelLoader")
                || tag.contains("TFVipContractModelLoader")
                || tag.contains("OgvOpenMembershipPredictTFClient")
                || tag.contains("VipOpenMembershipPredictTFClient")
                || tag.contains("TfOpenMembershipLogDataCollectorAndReporter")
                || tag.contains("TFOpenMEModelLoader")
                || tag.contains("TfOpenMemberReportEventLoader");
    }

    private static void capturePage(final Object bridge, final Trace trace) {
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Object web = call(bridge, "getJsbWeb");
                    Object host = call(bridge, "getHostContext");
                    logFile(trace, "触发页面", "url=" + value(call(web, "getUrl"))
                            + " host=" + (host == null ? "null" : host.getClass().getSimpleName()));
                } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
    }

    private static String extractOutputScore(Object output) {
        try {
            if (output instanceof float[][]) {
                float[][] arr = (float[][]) output;
                if (arr.length > 0 && arr[0] != null && arr[0].length > 0) {
                    return String.format(Locale.US, "%.6f", arr[0][0]);
                }
            }
            return value(output);
        } catch (Throwable e) {
            return "<parse-err>";
        }
    }

    private static String describeInputTensor(Object input) {
        try {
            if (input instanceof int[][]) {
                int[][] a = (int[][]) input;
                if (a.length > 0 && a[0] != null) {
                    return "int[1][" + a[0].length + "]=" + value(a[0]);
                }
            } else if (input instanceof float[][][]) {
                float[][][] a = (float[][][]) input;
                if (a.length > 0 && a[0] != null) {
                    StringBuilder sb = new StringBuilder("float[1][").append(a[0].length).append("][1]=[");
                    for (int i = 0; i < a[0].length; i++) {
                        if (i > 0) sb.append(", ");
                        float v = (a[0][i] != null && a[0][i].length > 0) ? a[0][i][0] : 0f;
                        if (v == (int) v) sb.append((int) v); else sb.append(v);
                    }
                    return sb.append(']').toString();
                }
            }
            return value(input);
        } catch (Throwable e) {
            return "<tensor-err>";
        }
    }

    private static boolean isCoroutineSuspended(Object res) {
        return res != null && "COROUTINE_SUSPENDED".equals(String.valueOf(res));
    }

    private static boolean isCoroutineResumeArgs(Object[] args) {
        if (args == null) return false;
        for (int i = args.length - 1; i >= 0; --i) {
            Object o = args[i];
            if (o != null && isContinuation(o.getClass())) {
                Object label = field(o, "label");
                if (label instanceof Number && ((Number) label).intValue() < 0) return true;
            }
        }
        return false;
    }

    private static Trace findTrace(XC_MethodHook.MethodHookParam p) {
        Trace t = linked(p.thisObject);
        if (t != null) return t;
        if (p.args != null) for (int i = p.args.length - 1; i >= 0; --i) {
            t = linked(p.args[i]);
            if (t != null) return t;
        }
        return CURRENT.get();
    }

    private static Trace linked(Object o) {
        for (int i = 0; o != null && i < 24; i++) {
            Trace t = LINKS.get(o);
            if (t != null) return t;
            Object next = field(o, "completion");
            if (next == o) break;
            o = next;
        }
        return null;
    }

    private static void linkContinuationArgs(Object[] args, Trace t) {
        if (t == null || args == null) return;
        for (Object arg : args) {
            if (arg != null && isContinuation(arg.getClass())) LINKS.put(arg, t);
        }
    }

    private static boolean isContinuation(Class<?> c) {
        if (c == null) return false;
        if ("kotlin.coroutines.Continuation".equals(c.getName())) return true;
        for (Class<?> i : c.getInterfaces()) if (isContinuation(i)) return true;
        return isContinuation(c.getSuperclass());
    }

    private static void setCurrent(Trace trace) {
        if (trace == null) CURRENT.remove(); else CURRENT.set(trace);
    }

    private static Object field(ClassLoader loader, String className, String fieldName) {
        try {
            return field(Class.forName(className, false, loader), fieldName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object field(Object object, String name) {
        if (object == null) return null;
        boolean isStatic = object instanceof Class;
        Class<?> c = isStatic ? (Class<?>) object : object.getClass();
        for (; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(isStatic ? null : object);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Object findFirstFileField(Class<?> c) {
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == File.class) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(null);
                    if (v != null) return v;
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static Object call(Object object, String name) {
        if (object == null) return null;
        try { return XposedHelpers.callMethod(object, name); }
        catch (Throwable e) { return "<" + name + " unavailable>"; }
    }

    private static String fileInfo(Object object) {
        if (!(object instanceof File)) return value(object);
        File f = (File) object;
        return f.getName() + " (" + (f.exists() ? (f.length() / 1024) + "KB" : "不存在") + ")";
    }

    private static String formatShortTime(long ms) {
        if (ms <= 0) return String.valueOf(ms);
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date(ms));
    }

    private static String value(Object o) {
        try {
            if (o == null) return "null";
            if (o instanceof Throwable) return Log.getStackTraceString((Throwable) o);
            if (o.getClass().isArray()) {
                StringBuilder b = new StringBuilder("[");
                for (int i = 0; i < Array.getLength(o); i++) {
                    if (i > 0) b.append(", ");
                    b.append(value(Array.get(o, i)));
                    if (b.length() > 16384) { b.append("...<truncated>"); break; }
                }
                return b.append(']').toString();
            }
            String s = String.valueOf(o);
            return s.length() <= 16384 ? s : s.substring(0, 16384) + "...<truncated>";
        } catch (Throwable e) { return "<format-error " + e + ">"; }
    }

    private static void installContext() {
        try {
            Application app = AndroidAppHelper.currentApplication();
            if (app != null) initFile(app);
        } catch (Throwable ignored) {}
        synchronized (FILE_LOCK) {
            if (attachHooked) return;
            attachHooked = true;
        }
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try { initFile((Context) p.args[0]); }
                    catch (Throwable e) { Log.d(TAG, "FILE_INIT_FAIL " + e); }
                }
            });
        } catch (Throwable e) {
            logcatOnly("Application.attach hook fail: " + e);
        }
    }

    private static void initFile(Context context) {
        synchronized (FILE_LOCK) {
            if (logFile != null) return;
            try {
                processName = AndroidAppHelper.currentProcessName();
                if (processName == null) processName = context.getPackageName();
                // 优先写入外部应用专属目录：/storage/emulated/0/Android/data/<pkg>/files/vip_predict_trace/
                // 无需申请存储权限，非 Root 用户也可通过文件管理器 / ADB / MTP 读取；不可用时自动回退内部目录
                File baseDir = context.getExternalFilesDir(null);
                if (baseDir == null) {
                    baseDir = context.getFilesDir();
                }
                File dir = new File(baseDir, "vip_predict_trace");
                if (!dir.isDirectory() && !dir.mkdirs()) {
                    File fallback = new File(context.getFilesDir(), "vip_predict_trace");
                    if (!fallback.isDirectory() && !fallback.mkdirs()) {
                        throw new IllegalStateException("mkdir failed: " + dir + " & " + fallback);
                    }
                    dir = fallback;
                }
                logFile = new File(dir, processName.replaceAll("[^a-zA-Z0-9._-]", "_") + ".log");
            } catch (Throwable e) { Log.d(TAG, "FILE_INIT_FAIL " + e); return; }
        }
        logcatOnly("日志文件就绪 path=" + logFile.getAbsolutePath());
    }

    private static void logcatOnly(String msg) {
        Log.d(TAG, msg);
    }

    /**
     * 输出高可读性业务日志（同时写入 Logcat 与本地 .log 文件）。
     * 仅在当前进程首次产生有效业务事件时懒写入一行进程分隔头，彻底消除空启动刷屏。
     */
    private static void logFile(Trace trace, String action, String detail) {
        try {
            String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
            String traceTag = trace == null ? "[全局]" : "[#" + trace.id + " " + trace.label + "]";
            String line = stamp + " " + traceTag + " [" + action + "] "
                    + detail.replace("\r", "\\r").replace("\n", "\\n");
            for (int i = 0; i < line.length(); i += 1800) {
                Log.d(TAG, line.substring(i, Math.min(i + 1800, line.length())));
            }
            WRITER.execute(() -> append(line));
        } catch (Throwable e) {
            Log.d(TAG, "TRACE_LOG_FAIL " + e);
        }
    }

    private static void append(String line) {
        synchronized (FILE_LOCK) {
            try {
                if (logFile == null) {
                    if (EARLY.size() >= 256) { EARLY.removeFirst(); DROPPED.incrementAndGet(); }
                    EARLY.addLast(line);
                    return;
                }
                if (logFile.length() >= MAX_FILE_BYTES) {
                    File old = new File(logFile.getAbsolutePath() + ".1");
                    if (old.exists() && !old.delete()) throw new IllegalStateException("delete failed: " + old);
                    if (!logFile.renameTo(old)) throw new IllegalStateException("rotate failed: " + logFile);
                }
                try (FileOutputStream out = new FileOutputStream(logFile, true)) {
                    if (HEADER_WRITTEN.compareAndSet(false, true)) {
                        String header = "\n=== 进程 " + processName + " (pid=" + Process.myPid()
                                + ", " + Build.MODEL + " Android " + Build.VERSION.RELEASE + ") ===\n";
                        out.write(header.getBytes("UTF-8"));
                    }
                    while (!EARLY.isEmpty()) out.write((EARLY.removeFirst() + "\n").getBytes("UTF-8"));
                    long dropped = DROPPED.getAndSet(0);
                    if (dropped > 0) out.write(("[日志队列丢弃] count=" + dropped + "\n").getBytes("UTF-8"));
                    out.write((line + "\n").getBytes("UTF-8"));
                }
            } catch (Throwable e) {
                Log.d(TAG, "FILE_WRITE_FAIL " + e);
            }
        }
    }
}