/** Android snapshot adapter. Chart semantics and presentation are shared with the desktop. */
import type { OfflineDbState, StoredCard } from './offline-engine-entry';
import {reviewProfiles} from './offline-review';
import {normalizeSettings} from '../src/core/settings';
import {createStudyDayLocator, studyDayInterval, studyDayOffsetsBatch, studyHistoryCutoff} from '../src/core/study-day';
import {validLearnedMemory, missingFastTrack, memoryTime} from '../src/core/memory-gap';
import {aggregateReviewFacts, createStatsWindows, studyDayDateKey, type ReviewBucketRow} from '../src/study/analytics/stats-review-facts';
import {aggregateCardSnapshot} from '../src/study/analytics/stats-card-snapshot';
import {simulateReviews,sampleDecay,previewDecay} from '../src/study/analytics/stats-simulation';
import * as charts from '../src/ui/statistics/statistics-charts';
import {el, renderHistogramSvg} from '../src/ui/statistics/statistics-svg';
import {renderCardCurve} from '../src/ui/statistics/statistics-card-curve';
import type {CardCurvePoint, TodoCountsData, TodoCountSet} from '../src/core/models';

type Engine = (deck:string|null)=>Promise<any>;
type Facts = Record<string,{beforeStage?:number;interval?:number;durationMs?:number;kind?:number;factor?:number;after?:any;algorithm?:string}>;
type Log = OfflineDbState['logs'][number] & {ivl?:number;dur?:number;kind?:number;factor?:number};
const DAY=86400000;
function emptyTodoCountSet(): TodoCountSet {
  return { fresh: 0, regular: 0, pausedCloze: 0, completed: 0, hold: 0, buried: 0, total: 0 };
}
function eligible(log:Log,now:number,extras:Facts|null) {
  if(log.undoneAt!=null || !(log.reviewedAt>0) || log.reviewedAt>now) return false;
  if(log.rating!==1 && log.rating!==2 && log.rating!==3 && log.rating!==4) return false;
  const row=extras && log.eventId ? extras[log.eventId] : log;
  const kind=row?.kind;
  return kind==null || kind===0 || kind===1 || kind===2 || (kind===3 && row?.factor!==0);
}

export async function chartData(db:OfflineDbState, cards:StoredCard[], now:number, extras:Facts|null, schedulerFor:Engine) {
  const hour=normalizeSettings(db.settings).dayStartHour;
  const windows=createStatsWindows(now,hour,'all');
  const profiles=reviewProfiles(db);
  const tests:StoredCard[]=[];
  const ids=new Set<string>();
  const allScopeIds=new Set<string>();
  const deckIds=new Set<string>();
  for(const c of cards){
    allScopeIds.add(c.id);
    if(c.kind==='cloze'){ tests.push(c); ids.add(c.id); deckIds.add(c.deckId); }
  }
  const schedulers=new Map();
  for(const id of deckIds) schedulers.set(id,await schedulerFor(id));
  function* cardRows(){
    for(const c of tests){
      const state=c.state||{};
      const last=memoryTime(state.lastReviewAt);
      yield {...state,stage:c.stage,enabled:Number(c.enabled),buriedUntil:c.buriedUntil,dueAt:c.dueAt,
        lastReviewAt:Number.isFinite(last)?last:null,stateDueAt:state.dueAt,createdAt:c.createdAt,
        reviewDeckId:c.deckId,algorithm_version:c.algorithmVersion??null};
    }
  }
  const snapshot=aggregateCardSnapshot(cardRows(),{
    ...windows,resolveFsrsVersion:id=>profiles.resolve(id).fsrsVersion,
    forgettingCurve:(id,memory,last,date,elapsedDays)=>{
      const s=schedulers.get(id);
      return s.model.forgettingCurve(memory,elapsedDays ?? Math.max(0,s.chrono.difference(last,date)));
    }
  });
  if(db.logs.length>5000 && typeof setTimeout==='function'){
    await new Promise<void>(r=>setTimeout(r,0));
  }
  let unknown=0;
  const grouped=new Map<number,ReviewBucketRow>();
  for(let i=0;i<db.logs.length;i++){
    const log=db.logs[i] as Log;
    if(!log || log.undoneAt!=null || !(log.reviewedAt>0) || log.reviewedAt>now || !ids.has(log.nodeId)) continue;
    const rating=log.rating;
    if(rating!==1 && rating!==2 && rating!==3 && rating!==4) continue;
    const ext=extras && log.eventId ? extras[log.eventId] : undefined;
    const kind=ext ? ext.kind : log.kind;
    if(!(kind==null || kind===0 || kind===1 || kind===2 || (kind===3 && (ext ? ext.factor : log.factor)!==0))) continue;
    const beforeStage=ext ? ext.beforeStage : log.beforeStage;
    const stage=kind!=null?kind+1:beforeStage??log.beforeStage;
    const interval=log.lastInterval??(ext ? ext.interval : log.ivl);
    const duration=ext ? ext.durationMs : log.dur;
    const knownTime=typeof duration==='number' && Number.isFinite(duration) && duration>=0;
    if(stage==null || (stage===2 && interval==null)) { unknown++; continue; }
    const bucket=Math.floor(log.reviewedAt/900000);
    const firstSecond=log.reviewedAt%900000<1000?1:0;
    const st=stage??-1;
    const ivlBand=interval==null?-1:interval>=21?2:interval>=1?1:0;
    const gKey=bucket*2048+rating*256+((st+1)&15)*16+(ivlBand+1)*2+firstSecond;
    const prev=grouped.get(gKey);
    if(prev){
      prev.cnt+=1;
      if(knownTime) prev.durMs+=duration;
      else prev.missingTime+=1;
    }else{
      grouped.set(gKey,{bucket,firstSecond,rating,stage:st,ivlBand,cnt:1,durMs:knownTime?duration:0,missingTime:knownTime?0:1});
    }
  }
  const review=aggregateReviewFacts(grouped.values(),windows);
  const locator=createStudyDayLocator(windows.todayStart,hour);
  const readingBuckets:number[]=[];
  for(const log of db.readingLogs){
    if(log.undoneAt!=null||!allScopeIds.has(log.nodeId)||log.reviewedAt<=0||log.reviewedAt>now)continue;
    if(log.action!=='soon') readingBuckets.push(Math.floor(log.reviewedAt/900000));
  }
  for(const c of cards){
    if(c.kind==='cloze' && c.enabled) continue;
    const readEnabled=c.kind==='cloze'?Boolean(c.readingEnabled):c.readingEnabled!==false;
    if(readEnabled && !c.tags.includes('hold') && c.readingEligible!==false){
      const releaseAt=Math.max(c.readingDueAt||now,c.readingBuriedUntil||0);
      readingBuckets.push(Math.floor(releaseAt/900000));
    }
  }
  if(readingBuckets.length) locator.preloadBuckets(readingBuckets);
  const calendar:Record<string,number>={};
  const due:Record<string,number>={};
  const readingToday={actionCount:0,readCount:0,laterCount:0,soonCount:0,doneCount:0};
  const thirtyDaysStart=windows.todayStart-29*DAY;
  const readingSummary30={actions:0,read:0,later:0,done:0,studiedDays:0};
  const studiedDaySet=new Set<string>();
  const latestAction=new Map<string,{at:number;eventId:string;action:string}>();
  for(const log of db.readingLogs){
    if(log.undoneAt!=null||!allScopeIds.has(log.nodeId)||log.reviewedAt<=0||log.reviewedAt>now)continue;
    const prev=latestAction.get(log.nodeId);
    if(!prev || log.reviewedAt>prev.at || (log.reviewedAt===prev.at && String(log.eventId||'')>prev.eventId)){
      latestAction.set(log.nodeId,{at:log.reviewedAt,eventId:String(log.eventId||''),action:log.action});
    }
    if(log.action==='soon')continue;
    const key=locator.dateKey(log.reviewedAt);
    calendar[key]=(calendar[key]||0)+1;
    if(log.reviewedAt>=windows.todayStart){
      readingToday.actionCount++;
      if(log.action==='read') readingToday.readCount++;
      else if(log.action==='later') readingToday.laterCount++;
      else if(log.action==='dismiss') readingToday.doneCount++;
    }
    if(log.reviewedAt>=thirtyDaysStart){
      readingSummary30.actions++;
      studiedDaySet.add(key);
      if(log.action==='read') readingSummary30.read++;
      else if(log.action==='later') readingSummary30.later++;
      else if(log.action==='dismiss') readingSummary30.done++;
    }
  }
  readingSummary30.studiedDays=studiedDaySet.size;
  const includingInactive=emptyTodoCountSet();
  const excludingInactive=emptyTodoCountSet();
  for(const c of cards){
    if(c.kind==='cloze' && c.enabled) continue;
    const readEnabled=c.kind==='cloze'?Boolean(c.readingEnabled):c.readingEnabled!==false;
    const isHold=c.tags.includes('hold');
    const isDismissed=!readEnabled && latestAction.get(c.id)?.action==='dismiss';
    if(c.kind==='cloze' && !readEnabled && !isHold && !isDismissed) continue;
    const isBuried=readEnabled && (c.readingBuriedUntil||0)>now;
    const effBuried=!isHold && isBuried;
    const isPausedCloze=c.kind==='cloze' && (Number(c.stage||0)>0 || Boolean(c.readingOrigin?.paused));
    const bucket: 'fresh' | 'regular' | 'pausedCloze' | 'completed' =
      isDismissed || (!isHold && !readEnabled)
        ? 'completed'
        : isPausedCloze
          ? 'pausedCloze'
          : Number(c.readingReps||0)>0
            ? 'regular'
            : 'fresh';
    includingInactive.total++;
    includingInactive[bucket]++;
    excludingInactive.total++;
    if(isHold) excludingInactive.hold++;
    else if(effBuried) excludingInactive.buried++;
    else excludingInactive[bucket]++;
    if(readEnabled && !isHold && c.readingEligible!==false){
      const releaseAt=Math.max(c.readingDueAt||now,c.readingBuriedUntil||0);
      const key=locator.dateKey(releaseAt);
      due[key]=(due[key]||0)+1;
    }
  }
  const todoCounts: TodoCountsData = { includingInactive, excludingInactive };
  return {review,snapshot,unknown,today:windows.studyToday,calendar,due,todoCounts,readingToday,readingSummary30};
}

let statsMountSeq=0;
export function mountStatistics(host:HTMLElement,data:Awaited<ReturnType<typeof chartData>>,mode:'review'|'todo'='review') {
  const {review:r,snapshot:s,today,unknown}=data;
  const span='all';
  const seq=String(++statsMountSeq);
  host.dataset.statsMountSeq=seq;

  if(mode==='todo'){
    const todoOffsets:number[]=[];
    for(let o=-29;o<=30;o++) todoOffsets.push(o);
    const todoAnchor=new Date(today+'T12:00:00').getTime();
    const dayByOffset=new Map(studyDayOffsetsBatch(todoAnchor,0,todoOffsets).map(info=>[info.offset,info.dateKey]));
    const dayAt=(offset:number)=>dayByOffset.get(offset)??today;
    const buildBars=(title:string,from:number,values:Record<string,number>,unit:string)=>{
      const columns=Array.from({length:30},(_,i)=>{
        const key=dayAt(from+i),value=values[key]||0;
        return {x0:i+from,x1:i+from+1,segments:[{value,color:'var(--text-accent)'}],tooltip:()=>[key,value+' '+unit]};
      });
      return renderHistogramSvg(title,columns,{domainX:[from,from+30]});
    };
    const past=Object.entries(data.due).reduce((sum,[k,n])=>k<today?sum+n:sum,0);
    const futureTotal=Object.entries(data.due).reduce((sum,[k,n])=>k>today?sum+n:sum,0);
    const tomorrow=dayAt(1);
    const forecastCard=charts.makeCard('到期预测');
    forecastCard.body.append(
      buildBars('将来要到期的待办（30 天）',0,data.due,'张待办'),
      charts.renderSummaryTable([
        ['历史积压',String(past)],
        ['今天到期',String(data.due[today]||0)],
        ['明天到期',String(data.due[tomorrow]||0)],
        ['未来到期待办',String(futureTotal)],
      ]),
    );
    const s30=data.readingSummary30||{actions:0,read:0,later:0,done:0,studiedDays:0};
    const avg=s30.studiedDays?`${Number((s30.actions/s30.studiedDays).toFixed(2))} 次/天`:'—';
    const dailyCard=charts.makeCard('每日待办动作');
    dailyCard.body.append(
      buildBars('每日阅读动作（30 天）',-29,data.calendar,'次待办'),
      charts.renderSummaryTable([
        ['期间待办动作',String(s30.actions)],
        ['读完 / 稍后 / 完成',`${s30.read} / ${s30.later} / ${s30.done}`],
        ['处理天数',`${s30.studiedDays} / 30`],
        ['平均（只计处理天）',avg],
      ]),
    );
    host.replaceChildren(
      charts.renderReadingTodayCard(data.readingToday),
      charts.renderCalendarCard(data.calendar,'次待办',today),
      charts.renderTodoCountsCard(data.todoCounts),
      forecastCard.card,
      dailyCard.card,
    );
    return;
  }

  const headNodes:HTMLElement[]=[];
  if(unknown)headNodes.push(el('p',unknown+' 条旧评价缺少学习阶段或间隔，已从分组图表中排除。','preference-hint'));
  headNodes.push(
    charts.renderTodayCard(r.todayDetail),
    charts.renderFutureDueCard(s.futureDue),
    charts.renderCalendarCard(r.calendar,'次复习',today),
  );
  host.replaceChildren(...headNodes);

  const restBuilders:Array<()=>HTMLElement>=[
    ()=>charts.renderReviewsCard(r.reviews,span),
    ()=>charts.renderCardCountsCard(s.cardCounts),
    ()=>charts.renderIntervalDistributionCard(s.intervals,'复习间隔','复习卡片再次出现前的间隔。','间隔中位数'),
    ()=>charts.renderIntervalDistributionCard(s.stability,'卡片记忆稳定期','记忆可提取性下降至 90% 的时间间隔。','记忆稳定期中位数'),
    ()=>charts.renderDifficultyCard(s.difficulty),
    ()=>charts.renderRetrievabilityCard(s.retrievability),
    ()=>charts.renderTrueRetentionCard(r.trueRetention,span),
    ()=>charts.renderHourlyCard(r.hourlyBreakdown,span),
    ()=>charts.renderAnswerButtonsCard(r.answerButtons,span),
    ()=>charts.renderAddedCard(s.addedDays,span),
  ];

  if(typeof requestAnimationFrame==='function'){
    let idx=0;
    const step=()=>{
      if(host.dataset.statsMountSeq!==seq || !host.isConnected) return;
      const end=Math.min(restBuilders.length,idx+3);
      const frag=document.createDocumentFragment();
      while(idx<end) frag.append(restBuilders[idx++]!());
      host.append(frag);
      if(idx<restBuilders.length) requestAnimationFrame(step);
    };
    requestAnimationFrame(step);
  }else{
    const frag=document.createDocumentFragment();
    for(const build of restBuilders) frag.append(build());
    host.append(frag);
  }
}

export async function mountMemory(host:HTMLElement,db:OfflineDbState,c:StoredCard,extras:Facts,schedulerFor:Engine){
  const scheduler=await schedulerFor(c.deckId);
  const profile=reviewProfiles(db).resolve(c.deckId);
  const now=Date.now(), hour=normalizeSettings(db.settings).dayStartHour;
  const cutoff=studyHistoryCutoff(profile.ignoreRevlogsBefore,hour);
  const logs=db.logs.filter(l=>l.nodeId===c.id && l.reviewedAt>=cutoff && eligible(l,now,extras)).sort((a,b)=>a.reviewedAt-b.reviewedAt);
  const rows:CardCurvePoint[]=[];
  let memory:any=null;
  let last=0;
  const elapsed=(at:number,to:number)=>studyDayInterval(at,to,hour);
  for(const [i,log] of logs.entries()){
    const fact=log.eventId?extras[log.eventId]:undefined;
    const at=log.reviewedAt, until=logs[i+1]?.reviewedAt??now;
    const row:CardCurvePoint={at,until,rating:log.rating,id:log.eventId||String(i),source:'gap',probabilities:[],stability:null,difficulty:null};
    rows.push(row);
    const snap=fact?.after;
    const initial=(fact?.beforeStage??log.beforeStage)===0;
    if(initial){memory=null;last=0;}
    if(memory||initial){
      const elapsedDays=last?elapsed(last,at):0;
      const retrievability=memory?scheduler.model.forgettingCurve(memory,elapsedDays):1;
      memory=scheduler.model.step({memoryState:memory??{stability:0,difficulty:0,stabilityFast:0},elapsedDays,retrievability,rating:log.rating});
      row.source='replay';
    }else if(!cutoff && snap && fact?.algorithm==='ts-fsrs/6.0.0:'+profile.fsrsVersion && (!snap.cardId||snap.cardId===c.id)
        && memoryTime(snap.lastReviewAt)===at && validLearnedMemory(snap) && !missingFastTrack(fact.algorithm,profile.fsrsVersion,snap.stabilityFast)){
      memory=snap;row.source='snapshot';
    }
    last=at;
    if(!memory)continue;
    row.stability=memory.stability;row.difficulty=memory.difficulty;
    row.probabilities=sampleDecay(until-at,now-logs[Math.floor(i/256)*256].reviewedAt,d=>scheduler.model.forgettingCurve(memory,d));
    if(!row.probabilities.length){row.source='gap';memory=null;}
    if(row.source==='snapshot')memory=null;
  }
  const state=c.state;
  const when=memoryTime(state?.lastReviewAt);
  const missing=state && c.stage!==0 && missingFastTrack(c.algorithmVersion??null,profile.fsrsVersion,state.stabilityFast);
  const curve=when && validLearnedMemory(state) && !missing ? Array.from({length:81},(_,i)=>{
    const days=i*30/80;
    return {days,probability:scheduler.model.forgettingCurve(state,scheduler.chrono.difference(new Date(when),new Date(now+days*DAY)))};
  }):[];
  const curvePreview=curve.length?previewDecay((c.dueAt-when)/DAY,(now-when)/DAY,d=>scheduler.model.forgettingCurve(state,d)):[];
  const history=rows.reverse();
  function page(from:number) {
    const curveHistory=history.slice(from,from+256);
    return {curveHistory,curveCursor:history.length>from+256?curveHistory.at(-1):null};
  }
  let offset=0;
  renderCardCurve(host,{el,number:String,sequence:0,request:async()=>page(offset+=256)} as any,
    {id:c.id,settings:profile,...page(0),state,forecastAt:now,curve,curvePreview,retrievability:curve[0]?.probability??null,
      simulation:simulateReviews(scheduler.model),memoryGap:missing?'missing-fast':rows.some(row=>row.source==='gap')?'history-gap':null} as any,0);
}
