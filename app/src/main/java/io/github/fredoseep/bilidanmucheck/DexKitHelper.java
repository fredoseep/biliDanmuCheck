package io.github.fredoseep.bilidanmucheck;

import android.util.Log;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.FindField;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.FieldMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.ClassData;
import org.luckypray.dexkit.result.FieldData;
import org.luckypray.dexkit.result.MethodData;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * DexKit 扫描与缓存管理。
 *
 * 新增扫描项只需两步（缓存读写已自动处理，无需再手写 getProperty / setProperty）：
 * 1. 在下方声明一个 public String 字段（可选写默认值）。
 * 2. 在 resolve() 中加一个 scan("名称", () -> { ... resolvedFields.add("字段名"); }); 块。
 */
public class DexKitHelper {

    private static final String TAG = "dexkitHelper";
    // 修改此版本号可强制所有设备重新扫描一次
    private static final String CACHE_SCHEMA = "11-vip-cancel-trace";

    // 开启测试模式时强制扫描并打印结果
    public final boolean IS_TESTING = BuildConfig.DEBUG;

    // ==================== 1. 进度条标记（Progress） ====================
    public String PROGRESS_VIEW_CLASS_NAME = "";
    public String PROGRESS_POINT_CLASS_NAME = "";
    public String PROGRESS_UI_STATE_CLASS_NAME = "";
    public String PROGRESS_MARKER_UI_CLASS_NAME = "";
    public String PROGRESS_DRAW_CLASS_NAME = "";

    // ==================== 2. 弹幕引擎（Chronos） ====================
    public String CHRONOS_ENGINE_CLASS_NAME = "com.bilibili.cron.ChronosEngine";
    public String CHRONOS_PACKAGE_CLASS_NAME = "com.bilibili.cron.ChronosPackage";
    public String CHRONOS_CREATE_PACKAGE_METHOD_NAME = "createPackageFromFile";
    public String CHRONOS_RPC_CLASS_NAME = "tv.danmaku.biliplayerv2.service.interact.biz.chronos.chronosrpc.a";
    public String INTERNATIONAL_CHRONOS_RPC_CLASS_NAME = "com.bilibili.common.chronoscommon.o";
    public String INTERNATIONAL_INVOKE_METHOD_NAME = "f";

    // ==================== 3. 页面与广告过滤 ====================
    public String DESCRIPTION_TEXTVIEW_CLASS_NAME = "Ym1.a";
    public String PEGASUS_MODEL_CLASS_NAME = "U9.h";
    public String PEGASUS_RESPONSE_PARSER_CLASS_NAME = "";
    public String PEGASUS_SUS_GSON_PARSER_PARSER_METHOD_NAME = "";

    public String BASE_SPLASH_CLASS_NAME = "tv.danmaku.bili.splash.ad.page.BaseSplash";
    public String SPLASH_READY_METHOD_NAME = "k8";
    public String SPLASH_SKIP_METHOD_NAME = "Sf";

    public String VIDEO_MENTIONED_COMPONENT_CLASS_NAME = "com.bilibili.ship.theseus.ugc.intro.videomentioned.module.l";
    public String VIEW_ENTRY_CLASS_NAME = "com.bilibili.app.gemini.ui.UIComponent$ViewEntry";
    public String UI_COMPONENT_B_CLASS_NAME = "com.bilibili.app.gemini.ui.UIComponent$b";

    public String HOME_CARD_ADAPTER_CLASS_NAME = "ct0.c";
    public String CARD_INFO_SETTING_METHOD_NAME = "m";

    public String NATIVE_WEBVIEW_SUB_CLASS_NAME = "com.bilibili.app.comm.bh.NativeWebView$d";
    public String NETWORK_SHOW_TOAST_SERVICE_CLASS_NAME = "com.bilibili.ship.theseus.united.player.mediaplay.network.m";
    public String NETWORK_SHOW_TOAST_SERVICE_METHOD_NAME = "f";
    public String REQUEST_INTERCEPTOR = "";
    public String IS_POP_UP_AD_VALID_METHOD_NAME = "K";

    // ==================== 4. 大会员 TFLite 预测追踪 ====================
    public String VIP_OPEN_MEMBERSHIP_PREDICT_SCORE_METHOD_NAME = "d";
    // 按行存储 "类名#方法名#阶段标签"，供 VipPredictTrace 读取
    public String VIP_TRACE_TARGETS = "";

    // 记录本次扫描成功解析出的字段，只把这些字段写入缓存
    private final Set<String> resolvedFields = new HashSet<>();

    public void resolve(XC_LoadPackage.LoadPackageParam lpparam) {
        resolvedFields.clear();

        File apkFile = new File(lpparam.appInfo.sourceDir);
        long currentApkTime = apkFile.lastModified();
        long currentModuleTime = getModuleApkTime();

        File cacheFile = new File(lpparam.appInfo.dataDir, "cache/dexkit_hook_cache.properties");
        Log.d(TAG, "cache file directory: " + cacheFile.getPath());

        Properties cacheProps = new Properties();
        boolean needScan = true;

        if (cacheFile.exists()) {
            try (FileInputStream fis = new FileInputStream(cacheFile)) {
                cacheProps.load(fis);
                String cachedApkTime = cacheProps.getProperty("apk_last_modified");
                String cachedModuleTime = cacheProps.getProperty("module_last_modified");

                if (String.valueOf(currentApkTime).equals(cachedApkTime)
                        && String.valueOf(currentModuleTime).equals(cachedModuleTime)
                        && currentModuleTime != 0
                        && CACHE_SCHEMA.equals(cacheProps.getProperty("cache_schema"))) {
                    Log.d(TAG, "Hit DexKit cache. Neither host nor module updated, skipping scan.");
                    loadCacheFields(cacheProps);
                    needScan = false;
                }
            } catch (Exception e) {
                Log.d(TAG, "Failed to read cache, forcing rescan:\n" + Log.getStackTraceString(e));
            }
        }

        if (!needScan && !IS_TESTING) {
            return;
        }

        Log.d(TAG, "Starting DexKit deep scan...");
        try (DexKitBridge bridge = DexKitBridge.create(lpparam.appInfo.sourceDir)) {
            if (bridge == null) {
                Log.d(TAG, "DexKit initialization failed!");
                return;
            }

            // -------------------- 进度条标记 --------------------
            scan("ProgressLegacyMarkers", () -> {
                List<ClassData> viewList = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create().usingStrings("PlayerDotSeekBar")));
                logMatches("Progress.legacyView", viewList);
                ClassData view = requireUnique("Progress.legacyView", viewList);

                List<ClassData> pointList = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create().addMethod(MethodMatcher.create()
                                .name("<init>")
                                .paramTypes("int", "int", "boolean", "java.lang.Integer", "java.lang.Float",
                                        "kotlin.jvm.functions.Function1"))));
                logMatches("Progress.legacyPoint", pointList);
                ClassData point = requireUnique("Progress.legacyPoint", pointList);

                PROGRESS_VIEW_CLASS_NAME = view.getName();
                PROGRESS_POINT_CLASS_NAME = point.getName();
                resolvedFields.add("PROGRESS_VIEW_CLASS_NAME");
                resolvedFields.add("PROGRESS_POINT_CLASS_NAME");
            });

            scan("ProgressMarkers", () -> {
                List<ClassData> stateList = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create().usingStrings("PlayerProgressUiState(position=")));
                ClassData state = requireUnique("Progress.uiState", stateList);

                List<ClassData> markerList = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create().usingStrings("PlayerProgressMarkerUiState(position=")));
                ClassData marker = requireUnique("Progress.markerUiState", markerList);

                List<ClassData> drawList = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create()
                                .addField(FieldMatcher.create().type(state.getName()))
                                .addField(FieldMatcher.create().type("java.util.List"))
                                .addMethod(MethodMatcher.create()
                                        .name("invoke")
                                        .paramTypes("java.lang.Object")
                                        .returnType("java.lang.Object"))));
                ClassData draw = requireUnique("Progress.drawLambda", drawList);

                PROGRESS_UI_STATE_CLASS_NAME = state.getName();
                PROGRESS_MARKER_UI_CLASS_NAME = marker.getName();
                PROGRESS_DRAW_CLASS_NAME = draw.getName();
                resolvedFields.add("PROGRESS_UI_STATE_CLASS_NAME");
                resolvedFields.add("PROGRESS_MARKER_UI_CLASS_NAME");
                resolvedFields.add("PROGRESS_DRAW_CLASS_NAME");
            });

            // -------------------- 弹幕引擎（Chronos） --------------------
            scan("ChronosNative", () -> {
                CHRONOS_ENGINE_CLASS_NAME = findNativeClass(bridge, "nativeRunPackage", CHRONOS_ENGINE_CLASS_NAME);
                CHRONOS_PACKAGE_CLASS_NAME = findNativeClass(bridge, "nativeCreateFromFile", CHRONOS_PACKAGE_CLASS_NAME);
                resolvedFields.add("CHRONOS_ENGINE_CLASS_NAME");
                resolvedFields.add("CHRONOS_PACKAGE_CLASS_NAME");

                ClassData pkgClass = bridge.getClassData(CHRONOS_PACKAGE_CLASS_NAME);
                List<MethodData> factories = bridge.findMethod(FindMethod.create()
                        .searchInClass(Collections.singleton(pkgClass))
                        .matcher(MethodMatcher.create()
                                .paramTypes("android.content.Context", "java.io.File")
                                .returnType(CHRONOS_PACKAGE_CLASS_NAME)));
                logMatches("Chronos.packageFactory", factories);
                CHRONOS_CREATE_PACKAGE_METHOD_NAME = requireUnique("Chronos.packageFactory", factories).getMethodName();
                resolvedFields.add("CHRONOS_CREATE_PACKAGE_METHOD_NAME");
            });

            scan("ChronosRpc", () -> {
                List<MethodData> result = bridge.findMethod(FindMethod.create()
                        .matcher(MethodMatcher.create().usingStrings("DmsegLoader")));
                if (result.isEmpty()) {
                    result = bridge.findMethod(FindMethod.create()
                            .matcher(MethodMatcher.create().usingStrings("CommonDanmakuWorkFlows")));
                }
                Set<String> classes = new LinkedHashSet<>();
                for (MethodData method : result) {
                    classes.add(method.getClassName());
                }
                CHRONOS_RPC_CLASS_NAME = classes.size() == 1 ? classes.iterator().next() : "";
                if (!CHRONOS_RPC_CLASS_NAME.isEmpty()) {
                    resolvedFields.add("CHRONOS_RPC_CLASS_NAME");
                }
                Log.d(TAG, "[ChronosRpc] candidates=" + classes);
            });

            scan("InternationalChronosRpc", () -> {
                List<ClassData> matches = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create().usingStrings(
                                "EnhancedChronosPackageRunner",
                                "DestroyInputSurface: chronos engine is invalid!"
                        )));
                logMatches("Chronos.runner", matches);

                Map<String, MethodData> registrations = new LinkedHashMap<>();
                for (ClassData candidate : matches) {
                    List<ClassData> scopes = new ArrayList<>();
                    scopes.add(candidate);
                    ClassData outer = getOuterClass(bridge, candidate);
                    if (outer != null) {
                        scopes.add(outer);
                    }
                    List<MethodData> methods = bridge.findMethod(FindMethod.create()
                            .searchInClass(scopes)
                            .matcher(MethodMatcher.create()
                                    .returnType("void")
                                    .paramTypes("java.lang.Class", "kotlin.jvm.functions.Function6")));
                    for (MethodData method : methods) {
                        registrations.put(method.getClassName() + "#" + method.getMethodName(), method);
                    }
                }
                MethodData registration = requireUnique("Chronos.runnerRegistration",
                        new ArrayList<>(registrations.values()));
                INTERNATIONAL_CHRONOS_RPC_CLASS_NAME = registration.getClassName();
                INTERNATIONAL_INVOKE_METHOD_NAME = registration.getMethodName();
                resolvedFields.add("INTERNATIONAL_CHRONOS_RPC_CLASS_NAME");
                resolvedFields.add("INTERNATIONAL_INVOKE_METHOD_NAME");
            });

            // -------------------- 页面与广告过滤 --------------------
            scan("Description", () -> {
                List<ClassData> list = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create().usingStrings(
                                "UgcIntroductionComponent",
                                "onLongClick DescTagSpan"
                        )));
                logMatches("Description", list);
                if (!list.isEmpty()) {
                    ClassData outer = getOuterClass(bridge, list.get(0));
                    DESCRIPTION_TEXTVIEW_CLASS_NAME = outer != null ? outer.getName() : list.get(0).getName();
                    resolvedFields.add("DESCRIPTION_TEXTVIEW_CLASS_NAME");
                }
            });

            scan("PegasusModel", () -> {
                List<ClassData> list = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create()
                                .addInterface(ClassMatcher.create().className("com.bilibili.pegasus.data.base.BasePegasusPlayerData"))
                                .addField(FieldMatcher.create().type("com.bilibili.adcommon.data.AdInfo"))
                                .addField(FieldMatcher.create().type("com.bilibili.pegasus.HolderExtra"))
                                .addField(FieldMatcher.create().type("com.bilibili.ad.adview.pegasus.data.AdMode"))));
                logMatches("PegasusModel", list);
                if (!list.isEmpty()) {
                    PEGASUS_MODEL_CLASS_NAME = list.get(0).getName();
                    resolvedFields.add("PEGASUS_MODEL_CLASS_NAME");
                }
            });

            scan("PegasusParser", () -> {
                PEGASUS_RESPONSE_PARSER_CLASS_NAME = "";
                PEGASUS_SUS_GSON_PARSER_PARSER_METHOD_NAME = "";
                List<MethodData> methods = bridge.findMethod(FindMethod.create()
                        .matcher(MethodMatcher.create()
                                .usingStrings("pegasus start parse")
                                .paramTypes("okhttp3.ResponseBody")
                                .paramCount(1)
                                .returnType("com.bilibili.okretro.GeneralResponse")));
                logMatches("PegasusParser.fullResponse", methods);
                MethodData method = requireUnique("PegasusParser.fullResponse", methods);
                PEGASUS_RESPONSE_PARSER_CLASS_NAME = method.getClassName();
                PEGASUS_SUS_GSON_PARSER_PARSER_METHOD_NAME = method.getMethodName();
                resolvedFields.add("PEGASUS_RESPONSE_PARSER_CLASS_NAME");
                resolvedFields.add("PEGASUS_SUS_GSON_PARSER_PARSER_METHOD_NAME");
            });

            scan("VideoMentioned", () -> {
                List<ClassData> list = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create()
                                .usingStrings("VideoMentionedModuleComponent.TabContainer (VideoMentionedModuleComponent.kt")));
                logMatches("VideoMentioned", list);
                if (list.isEmpty()) return;

                ClassData componentClass = list.get(0);
                VIDEO_MENTIONED_COMPONENT_CLASS_NAME = componentClass.getName();
                resolvedFields.add("VIDEO_MENTIONED_COMPONENT_CLASS_NAME");

                List<MethodData> createMethods = bridge.findMethod(FindMethod.create()
                        .searchInClass(Collections.singleton(componentClass))
                        .matcher(MethodMatcher.create()
                                .paramTypes("android.content.Context", "android.view.ViewGroup")));
                for (MethodData md : createMethods) {
                    String returnType = md.getReturnTypeName();
                    if (!"java.lang.Object".equals(returnType)) {
                        VIEW_ENTRY_CLASS_NAME = returnType;
                        resolvedFields.add("VIEW_ENTRY_CLASS_NAME");
                        break;
                    }
                }

                int dollarIndex = VIEW_ENTRY_CLASS_NAME.indexOf('$');
                if (dollarIndex != -1) {
                    String outerPrefix = VIEW_ENTRY_CLASS_NAME.substring(0, dollarIndex + 1);
                    List<ClassData> implList = bridge.findClass(FindClass.create()
                            .matcher(ClassMatcher.create()
                                    .addInterface(ClassMatcher.create().className(VIEW_ENTRY_CLASS_NAME))
                                    .addMethod(MethodMatcher.create().name("<init>").paramCount(1))));
                    for (ClassData impl : implList) {
                        if (impl.getName().startsWith(outerPrefix)) {
                            UI_COMPONENT_B_CLASS_NAME = impl.getName();
                            resolvedFields.add("UI_COMPONENT_B_CLASS_NAME");
                            break;
                        }
                    }
                }
            });

            scan("Splash", () -> {
                List<ClassData> splashList = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create()
                                .usingStrings("onSplashReady， realReady = ", "showSkipButton, skip clicked")));
                logMatches("Splash.class", splashList);
                if (splashList.isEmpty()) return;

                ClassData splashClass = splashList.get(0);
                BASE_SPLASH_CLASS_NAME = splashClass.getName();
                resolvedFields.add("BASE_SPLASH_CLASS_NAME");

                List<MethodData> readyList = bridge.findMethod(FindMethod.create()
                        .searchInClass(Collections.singleton(splashClass))
                        .matcher(MethodMatcher.create()
                                .paramTypes("boolean")
                                .usingStrings("onSplashReady， realReady = ")));
                if (!readyList.isEmpty()) {
                    SPLASH_READY_METHOD_NAME = readyList.get(0).getMethodName();
                    resolvedFields.add("SPLASH_READY_METHOD_NAME");
                }

                List<MethodData> skipList = bridge.findMethod(FindMethod.create()
                        .searchInClass(Collections.singleton(splashClass))
                        .matcher(MethodMatcher.create()
                                .paramCount(0)
                                .usingStrings("showSkipButton, skip clicked")));
                if (!skipList.isEmpty()) {
                    SPLASH_SKIP_METHOD_NAME = skipList.get(0).getMethodName();
                    resolvedFields.add("SPLASH_SKIP_METHOD_NAME");
                }
            });

            scan("HomeCard", () -> {
                List<ClassData> adapterList = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create().usingStrings(
                                "BannerV8Data(idx=", ", cardType=", ", extraRptFields="
                        )));
                logMatches("HomeCard.adapter", adapterList);
                HOME_CARD_ADAPTER_CLASS_NAME = requireUnique("HomeCard.adapter", adapterList).getName();
                resolvedFields.add("HOME_CARD_ADAPTER_CLASS_NAME");

                List<MethodData> methodList = bridge.findMethod(FindMethod.create()
                        .searchInClass(adapterList)
                        .matcher(MethodMatcher.create().paramCount(1).paramTypes("java.util.List")));
                logMatches("HomeCard.method", methodList);
                CARD_INFO_SETTING_METHOD_NAME = requireUnique("HomeCard.method", methodList).getMethodName();
                resolvedFields.add("CARD_INFO_SETTING_METHOD_NAME");
            });

            scan("NativeWebView", () -> {
                List<ClassData> list = bridge.findClass(FindClass.create()
                        .searchPackages("com.bilibili.app.comm")
                        .matcher(ClassMatcher.create()
                                .superClass("android.webkit.WebViewClient")
                                .fieldCount(2)
                                .addMethod(MethodMatcher.create()
                                        .name("shouldInterceptRequest")
                                        .paramTypes("android.webkit.WebView", "android.webkit.WebResourceRequest"))
                                .addMethod(MethodMatcher.create()
                                        .name("onReceivedSslError")
                                        .paramTypes("android.webkit.WebView", "android.webkit.SslErrorHandler",
                                                "android.net.http.SslError"))));
                logMatches("NativeWebView", list);
                NATIVE_WEBVIEW_SUB_CLASS_NAME = requireUnique("NativeWebView", list).getName();
                resolvedFields.add("NATIVE_WEBVIEW_SUB_CLASS_NAME");
            });

            scan("NetworkToast", () -> {
                List<ClassData> classList = bridge.findClass(FindClass.create()
                        .searchPackages("com.bilibili.ship.theseus.united.player.mediaplay.network")
                        .matcher(ClassMatcher.create()
                                .usingStrings("show cellular toast, app once: ", ", already show: ")));
                logMatches("NetworkToast.class", classList);
                NETWORK_SHOW_TOAST_SERVICE_CLASS_NAME = requireUnique("NetworkToast.class", classList).getName();
                resolvedFields.add("NETWORK_SHOW_TOAST_SERVICE_CLASS_NAME");

                List<MethodData> methodList = bridge.findMethod(FindMethod.create()
                        .searchInClass(classList)
                        .matcher(MethodMatcher.create()
                                .usingStrings("NetworkShowToastService", "not china sim user, skip free data guide toast")));
                logMatches("NetworkToast.method", methodList);
                NETWORK_SHOW_TOAST_SERVICE_METHOD_NAME = requireUnique("NetworkToast.method", methodList).getMethodName();
                resolvedFields.add("NETWORK_SHOW_TOAST_SERVICE_METHOD_NAME");
            });

            scan("SpaceInterceptor", () -> {
                REQUEST_INTERCEPTOR = "";
                Class<?> api = Class.forName("com.bilibili.app.authorspace.local.utils.SpaceApi",
                        false, lpparam.classLoader);
                Set<Class<?>> targets = new LinkedHashSet<>();
                for (Method method : api.getDeclaredMethods()) {
                    boolean spaceEndpoint = false;
                    for (Annotation ann : method.getDeclaredAnnotations()) {
                        if ("retrofit2.http.GET".equals(ann.annotationType().getName())) {
                            String endpoint = String.valueOf(ann.annotationType().getMethod("value").invoke(ann));
                            spaceEndpoint = "https://app.bilibili.com/x/v2/space".equals(endpoint)
                                    || "/x/v2/space".equals(endpoint);
                        }
                    }
                    if (!spaceEndpoint) continue;
                    for (Annotation ann : method.getDeclaredAnnotations()) {
                        if ("com.bilibili.okretro.anno.RequestInterceptor".equals(ann.annotationType().getName())) {
                            Object target = ann.annotationType().getMethod("value").invoke(ann);
                            if (target instanceof Class<?>) {
                                targets.add((Class<?>) target);
                            }
                        }
                    }
                }
                if (targets.size() != 1) {
                    throw new IllegalStateException("SpaceApi interceptor count=" + targets.size());
                }
                Class<?> type = targets.iterator().next();
                type.getDeclaredConstructor();
                REQUEST_INTERCEPTOR = type.getName();
                resolvedFields.add("REQUEST_INTERCEPTOR");
            });

            scan("PausedPage", () -> {
                List<ClassData> classList = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create()
                                .className("com.bilibili.ship.theseus.united.page.pausedpage.PausedPageService")));
                logMatches("PausedPage.class", classList);
                if (classList.isEmpty()) return;

                List<MethodData> methodList = bridge.findMethod(FindMethod.create()
                        .searchInClass(classList)
                        .matcher(MethodMatcher.create()
                                .paramCount(1)
                                .returnType("boolean")
                                .paramTypes("kotlinx.coroutines.Job")));
                logMatches("PausedPage.method", methodList);
                if (!methodList.isEmpty()) {
                    IS_POP_UP_AD_VALID_METHOD_NAME = requireUnique("PausedPage.method", methodList).getMethodName();
                    resolvedFields.add("IS_POP_UP_AD_VALID_METHOD_NAME");
                }
            });

            // -------------------- 大会员 TFLite 预测追踪 --------------------
            scan("VipPredictMethod", () -> {
                List<ClassData> clientList = bridge.findClass(FindClass.create()
                        .matcher(ClassMatcher.create()
                                .className("com.bilibili.tensorflow.model.mem.VipOpenMembershipPredictTFClient")));
                List<MethodData> methodList = bridge.findMethod(FindMethod.create()
                        .searchInClass(requireScope("VipPredictMethod", clientList))
                        .matcher(MethodMatcher.create()
                                .paramCount(2)
                                .paramTypes("java.util.List", "java.nio.ByteBuffer")));
                logMatches("VipPredictMethod", methodList);
                VIP_OPEN_MEMBERSHIP_PREDICT_SCORE_METHOD_NAME = requireUnique("VipPredictMethod", methodList).getMethodName();
                resolvedFields.add("VIP_OPEN_MEMBERSHIP_PREDICT_SCORE_METHOD_NAME");
            });

            // 每一项 VIP 追踪目标独立 scan，互不影响，后续直接照抄加新项即可
            StringBuilder vipTargets = new StringBuilder();

            scan("VipTrace.WebClient", () -> {
                ClassData cls = findClassByNameOrString(bridge,
                        "com.bilibili.tensorflow.model.mem.VipOpenMembershipPredictTFClient");
                appendClassMethods(bridge, vipTargets, cls, "VIP_METHOD");
            });

            scan("VipTrace.OgvClient", () -> {
                ClassData cls = findClassByNameOrString(bridge,
                        "com.bilibili.tensorflow.model.mem.OgvOpenMembershipPredictTFClient");
                appendClassMethods(bridge, vipTargets, cls, "OGV_METHOD");
            });

            scan("VipTrace.LostClient", () -> {
                ClassData cls = findClassByNameOrString(bridge,
                        "com.bilibili.tensorflow.model.OgvVipContractLostPredictTFClient");
                appendClassMethods(bridge, vipTargets, cls, "LOST_METHOD");
            });

            scan("VipTrace.CancelClient", () -> {
                // 实时行为序列流失预测客户端（vip-model.tflite）
                ClassData cls = findClassByNameOrString(bridge,
                        "com.bilibili.tensorflow.model.OgvVipCancelPredictTFClient");
                appendClassMethods(bridge, vipTargets, cls, "CANCEL_METHOD");
            });

            scan("VipTrace.OpenModelLoader", () -> {
                // 开通预测模型加载器：com.bilibili.tensorflow.model.mem 包下持有 File/String 和协程加载方法的单例
                List<ClassData> candidates = bridge.findClass(FindClass.create()
                        .searchPackages("com.bilibili.tensorflow.model.mem")
                        .matcher(ClassMatcher.create()
                                .addField(FieldMatcher.create().type("java.io.File"))
                                .addField(FieldMatcher.create().type("java.lang.String"))
                                .addMethod(MethodMatcher.create()
                                        .paramTypes("kotlin.coroutines.jvm.internal.ContinuationImpl")
                                        .returnType("java.lang.Object"))));
                List<ClassData> matched = new ArrayList<>();
                for (ClassData c : candidates) {
                    if (!"com.bilibili.tensorflow.model.mem".equals(getPackageName(c.getName()))) continue;
                    List<FieldData> files = bridge.findField(FindField.create()
                            .matcher(FieldMatcher.create().declaredClass(c.getName()).type("java.io.File")));
                    List<MethodData> suspends = bridge.findMethod(FindMethod.create()
                            .searchInClass(Collections.singleton(c))
                            .matcher(MethodMatcher.create()
                                    .paramTypes("kotlin.coroutines.jvm.internal.ContinuationImpl")
                                    .returnType("java.lang.Object")));
                    if (files.size() >= 2 && suspends.size() >= 2) {
                        matched.add(c);
                    }
                }
                logMatches("VipTrace.OpenModelLoader", matched);
                ClassData cls = requireUnique("VipTrace.OpenModelLoader", matched);
                appendClassMethods(bridge, vipTargets, cls, "MODEL_METHOD");
            });

            scan("VipTrace.LostModelLoader", () -> {
                // 签约流失预测模型加载器（TFVipContractModelLoader / vip-contract-model.tflite）
                List<ClassData> list = bridge.findClass(FindClass.create()
                        .searchPackages("com.bilibili.tensorflow.model")
                        .matcher(ClassMatcher.create()
                                .usingStrings("TFVipContractModelLoader", "vip-contract-model.tflite")));
                logMatches("VipTrace.LostModelLoader", list);
                ClassData cls = requireUnique("VipTrace.LostModelLoader", list);
                appendClassMethods(bridge, vipTargets, cls, "LOST_MODEL_METHOD");
            });

            scan("VipTrace.CancelModelLoader", () -> {
                // 实时行为序列流失模型加载器（TFVipModelLoader / vip-model.tflite）
                List<ClassData> list = bridge.findClass(FindClass.create()
                        .searchPackages("com.bilibili.tensorflow.model")
                        .matcher(ClassMatcher.create()
                                .usingStrings("TFVipModelLoader", "vip-model.tflite")));
                logMatches("VipTrace.CancelModelLoader", list);
                ClassData cls = requireUnique("VipTrace.CancelModelLoader", list);
                appendClassMethods(bridge, vipTargets, cls, "CANCEL_MODEL_METHOD");
            });

            scan("VipTrace.EventLoader", () -> {
                ClassData cls = findClassByNameOrString(bridge,
                        "com.bilibili.tensorflow.data.mem.TfOpenMemberReportEventLoader");
                appendClassMethods(bridge, vipTargets, cls, "EVENT_METHOD");
            });

            scan("VipTrace.JsbService", () -> {
                ClassData cls = bridge.getClassData("com.bilibili.tensorflow.jsb.TfLiteModelService");
                appendClassMethods(bridge, vipTargets, cls, "JSB_METHOD");
            });

            scan("VipTrace.RemoteApi", () -> {
                // 持有 TfRemoteDataService 字段的远端画像/上报 API 包装类
                List<ClassData> list = bridge.findClass(FindClass.create()
                        .searchPackages("com.bilibili.tensorflow.data.api")
                        .matcher(ClassMatcher.create()
                                .addField(FieldMatcher.create().type("com.bilibili.tensorflow.data.api.TfRemoteDataService"))));
                logMatches("VipTrace.RemoteApi", list);
                for (ClassData cls : list) {
                    appendClassMethods(bridge, vipTargets, cls, "REMOTE_API");
                }
            });

            scan("VipTrace.LocalEventWrite", () -> {
                // 本地播放时长写入入口（排除 launchWithWorker 启动刷屏）
                List<MethodData> list = bridge.findMethod(FindMethod.create()
                        .matcher(MethodMatcher.create()
                                .usingStrings("tf_ogv_report_open_membership_switch")));
                logMatches("VipTrace.LocalEventWrite", list);
                Set<String> lines = new LinkedHashSet<>();
                for (MethodData method : list) {
                    if ("launchWithWorker".equals(method.getMethodName())) continue;
                    lines.add(method.getClassName() + "#" + method.getMethodName() + "#LOCAL_EVENT_WRITE\n");
                }
                for (String line : lines) {
                    vipTargets.append(line);
                }
            });

            VIP_TRACE_TARGETS = vipTargets.toString();
            if (!VIP_TRACE_TARGETS.isEmpty()) {
                resolvedFields.add("VIP_TRACE_TARGETS");
            }
            Log.d(TAG, "[VipResolve] targets=" + VIP_TRACE_TARGETS.replace('\n', ';'));

            // -------------------- 写入缓存 --------------------
            cacheProps.clear();
            cacheProps.setProperty("cache_schema", CACHE_SCHEMA);
            cacheProps.setProperty("apk_last_modified", String.valueOf(currentApkTime));
            cacheProps.setProperty("module_last_modified", String.valueOf(currentModuleTime));
            saveCacheFields(cacheProps);

            if (cacheFile.getParentFile() != null) {
                cacheFile.getParentFile().mkdirs();
            }
            try (FileOutputStream fos = new FileOutputStream(cacheFile)) {
                cacheProps.store(fos, "DexKit Obfuscation Cache for BiliBili");
                Log.d(TAG, "DexKit scan complete, results saved to cache.");
            }
        } catch (Exception e) {
            Log.d(TAG, "Exception during DexKit scan:\n" + Log.getStackTraceString(e));
        }
    }

    // ==================== 通用工具方法 ====================

    private static long getModuleApkTime() {
        try {
            String modulePath = MainHook.MODULE_PATH;
            if (modulePath != null && !modulePath.isEmpty()) {
                return new File(modulePath).lastModified();
            }
            Log.w(TAG, "Module path is empty; initZygote may not have run.");
        } catch (Exception e) {
            Log.d(TAG, "Failed to get module apk time:\n" + Log.getStackTraceString(e));
        }
        return 0;
    }

    /** 自动从缓存加载所有 public String 字段 */
    private void loadCacheFields(Properties props) {
        for (Field field : getClass().getDeclaredFields()) {
            if (!isCacheField(field)) continue;
            try {
                String defaultVal = (String) field.get(this);
                String cachedVal = props.getProperty(field.getName(), defaultVal != null ? defaultVal : "");
                field.set(this, cachedVal);
            } catch (IllegalAccessException e) {
                Log.d(TAG, "Failed to load cached field: " + field.getName(), e);
            }
        }
    }

    /** 自动把本次扫描成功的 public String 字段写入缓存 */
    private void saveCacheFields(Properties props) {
        for (Field field : getClass().getDeclaredFields()) {
            if (!isCacheField(field)) continue;
            String name = field.getName();
            if (!resolvedFields.contains(name)) continue;
            try {
                Object val = field.get(this);
                if (val instanceof String) {
                    props.setProperty(name, (String) val);
                }
            } catch (IllegalAccessException e) {
                Log.d(TAG, "Failed to save cached field: " + name, e);
            }
        }
    }

    private static boolean isCacheField(Field field) {
        int mod = field.getModifiers();
        return Modifier.isPublic(mod)
                && !Modifier.isStatic(mod)
                && !Modifier.isFinal(mod)
                && field.getType() == String.class;
    }

    /** 按精确类名查找，找不到时按短类名字符串兜底 */
    private static ClassData findClassByNameOrString(DexKitBridge bridge, String className) {
        ClassData cls = bridge.getClassData(className);
        if (cls != null) return cls;
        String simpleName = className.substring(className.lastIndexOf('.') + 1);
        List<ClassData> list = bridge.findClass(FindClass.create()
                .matcher(ClassMatcher.create().usingStrings(simpleName)));
        return list.size() == 1 ? list.get(0) : null;
    }

    /** 按 native 方法名定位所属类，找不到时回退到默认值 */
    private static String findNativeClass(DexKitBridge bridge, String nativeMethodName, String fallback) {
        List<ClassData> list = bridge.findClass(FindClass.create()
                .matcher(ClassMatcher.create().addMethod(MethodMatcher.create().name(nativeMethodName))));
        logMatches("Native." + nativeMethodName, list);
        if (list.size() == 1) return list.get(0).getName();
        if (list.isEmpty() && bridge.getClassData(fallback) != null) return fallback;
        throw new IllegalStateException(nativeMethodName + ": expected 1 class, actual=" + list.size());
    }

    /** 把一个类的所有普通方法登记到 VIP_TRACE_TARGETS（格式：类名#方法名#阶段标签） */
    private static void appendClassMethods(DexKitBridge bridge, StringBuilder out, ClassData cls, String stage) {
        if (cls == null) {
            Log.d(TAG, "[VipResolve] missing class for stage=" + stage);
            return;
        }
        List<MethodData> methods = bridge.findMethod(FindMethod.create()
                .searchInClass(Collections.singleton(cls))
                .matcher(MethodMatcher.create()));
        Set<String> names = new LinkedHashSet<>();
        for (MethodData m : methods) {
            String name = m.getMethodName();
            if (!name.startsWith("<")
                    && !"equals".equals(name)
                    && !"hashCode".equals(name)
                    && !"toString".equals(name)) {
                names.add(name);
            }
        }
        for (String name : names) {
            out.append(cls.getName()).append('#').append(name).append('#').append(stage).append('\n');
        }
        Log.d(TAG, "[VipResolve] " + stage + " -> " + cls.getName() + " (" + names.size() + " methods)");
    }

    private static String getPackageName(String className) {
        int lastDot = className.lastIndexOf('.');
        return lastDot < 0 ? "" : className.substring(0, lastDot);
    }

    @FunctionalInterface
    private interface ScanTask {
        void run() throws Exception;
    }

    private static void scan(String name, ScanTask task) {
        try {
            Log.d(TAG, "[DexKitScan] START " + name);
            task.run();
            Log.d(TAG, "[DexKitScan] END " + name);
        } catch (Exception | LinkageError e) {
            Log.d(TAG, "[DexKitScan] FAILED " + name + " (后续扫描继续)\n"
                    + Log.getStackTraceString(e));
        }
    }

    private static void logMatches(String name, List<?> results) {
        Log.d(TAG, "[DexKitMatch] " + name + ", count=" + (results == null ? 0 : results.size()));
    }

    private static <T> T requireUnique(String name, List<T> results) {
        if (results == null || results.size() != 1) {
            StringBuilder detail = new StringBuilder();
            if (results != null && !results.isEmpty()) {
                detail.append(", matches=[");
                for (int i = 0; i < results.size(); i++) {
                    if (i > 0) detail.append(", ");
                    detail.append(formatItem(results.get(i)));
                }
                detail.append(']');
            }
            throw new IllegalStateException(name + ": expected 1 result, actual="
                    + (results == null ? 0 : results.size()) + detail);
        }
        return results.get(0);
    }

    private static String formatItem(Object item) {
        if (item instanceof ClassData) return ((ClassData) item).getName();
        if (item instanceof MethodData) return ((MethodData) item).getClassName() + "#" + ((MethodData) item).getMethodName();
        if (item instanceof FieldData) return ((FieldData) item).getClassName() + "#" + ((FieldData) item).getName();
        return String.valueOf(item);
    }

    private static List<ClassData> requireScope(String name, List<ClassData> results) {
        requireUnique(name + ".classScope", results);
        return results;
    }

    public ClassData getOuterClass(DexKitBridge bridge, ClassData innerClassData) {
        String innerClassName = innerClassData.getName();
        int dollarIndex = innerClassName.indexOf('$');
        if (dollarIndex == -1) {
            return null;
        }
        String outerClassName = innerClassName.substring(0, dollarIndex);
        return bridge.getClassData(outerClassName);
    }
}