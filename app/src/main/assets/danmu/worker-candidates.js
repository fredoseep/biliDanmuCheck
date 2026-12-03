/* DanmuJump module resource: worker-candidates.js */
try{const senders=[];
    for(const row of h.elems||[]){const id=String(row.idStr||row.id||''),hash=String(row.midHash||'');
        if(!id||!/^[0-9a-f]{1,8}$/i.test(hash))continue;
        senders.push({id:id,hash:hash});
        if(senders.length>=128)cron.log('[DanmuSenderData]'+JSON.stringify({videoId:String(i),rows:senders.splice(0)}));
        }if(senders.length)cron.log('[DanmuSenderData]'+JSON.stringify({videoId:String(i),rows:senders}));
    cron.log('[DanmuJumpJS] sender segment cached videoId='+String(i)+' total='+(h.elems||[]).length);
    }catch(error){cron.log('[DanmuJumpJS] sender cache error '+String(error));
    }
try{
 const rows=h.elems||[],selected=[];
    let numeric=0,accepted=0,appearanceVotes=0;
    
 if(__DJ_CONFIG.enabled)for(const row of rows){const text=String(row.content||''),appearance=Number(row.progress),times=globalThis.__danmuJumpVoteCandidates(text,appearance);
        if(times.some(value=>value.voteSource==='text-time'))numeric++;
        if(!Number.isFinite(appearance)||appearance<0)continue;
        for(const parsed of times){if(!globalThis.__danmuJumpIsVote(Object.assign({text:text,appearanceMs:appearance},parsed)))continue;
            if(parsed.voteSource==='appearance-keyword')appearanceVotes++;
            accepted++;
            selected.push({id:String(row.idStr||row.id||'')+'@'+appearance,dmid:String(row.idStr||row.id||''),text:text,sentAtSeconds:Number(row.ctime)||null,appearanceMs:appearance,targetMs:parsed.targetMs,explicit:parsed.explicit,format:parsed.format,voteSource:parsed.voteSource,keyword:parsed.keyword});
            if(selected.length>=100)cron.log('[DanmuJumpData]'+JSON.stringify({workId:String(s),videoId:String(i),rows:selected.splice(0)}));
            }}
 if(selected.length)cron.log('[DanmuJumpData]'+JSON.stringify({workId:String(s),videoId:String(i),rows:selected}));
    
 cron.log('[DanmuJumpJS] segment '+JSON.stringify({workId:String(s),videoId:String(i),segmentIndex:t.index,total:rows.length,numericDanmaku:numeric,voteCandidates:accepted,appearanceVotes:appearanceVotes}));
    
}catch(error){cron.log('[DanmuJumpJS] candidate pipeline error '+String(error));
    }
