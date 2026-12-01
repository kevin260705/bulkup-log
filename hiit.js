// HIIT is a separate cardio session. It does not change the strength routine or running distance.
const HIIT_DEFAULT = {mode:'bike',warmup:480,work:30,recovery:90,rounds:6,cooldown:300,sound:true,voice:true,vibrate:true};
const HIIT_LIMITS = {warmup:[0,1800],work:[5,180],recovery:[10,600],rounds:[1,20],cooldown:[0,1800]};
let hiitUiKey='',hiitWebCueKey='',hiitWebCountdownKey='',hiitAudio=null;

function hiitNativeSupported(){return !!NATIVE&&typeof NATIVE.startHiit==='function';}
function hiitConfig(){return Object.assign({},HIIT_DEFAULT,store.hiitConfig||{});}
function hiitDuration(c,phase){return +c[phase]||0;}
function hiitPlannedSec(c){return c.warmup+c.rounds*(c.work+c.recovery)+c.cooldown;}
function hiitFmt(seconds){const n=Math.max(0,Math.ceil(seconds));return `${Math.floor(n/60)}:${String(n%60).padStart(2,'0')}`;}
function hiitMinutes(seconds){return seconds%60?hiitFmt(seconds):`${seconds/60}분`;}
function hiitSessionsOn(iso){return (store.hiitSessions||[]).filter(x=>localISO(new Date(x.completedAt))===iso).sort((a,b)=>b.completedAt-a.completedAt);}
function hiitDates(){return [...new Set((store.hiitSessions||[]).map(x=>localISO(new Date(x.completedAt))))].sort();}
function hiitCalSummary(iso){const entries=hiitSessionsOn(iso);return entries.length?`HIIT ${entries.length}회 · ${entries.map(x=>hiitFmt(x.actualSec)).join(', ')}`:'';}
function hiitRecord(done){
  if(!done||!done.id||!Number.isFinite(+done.completedAt))return;
  store.hiitSessions=store.hiitSessions||[];
  if(store.hiitSessions.some(x=>x.id===done.id))return;
  store.hiitSessions.push({id:String(done.id),completedAt:+done.completedAt,startedAt:+done.startedAt||0,
    actualSec:+done.actualSec||0,rounds:+done.rounds||0,doneRounds:+done.doneRounds||0,
    mode:done.mode==='run'?'run':'bike',config:done.config||{}});
  persist();
}
function hiitSnapshot(){
  if(hiitNativeSupported()){
    try{const state=JSON.parse(NATIVE.hiitState());if(state.completion){hiitRecord(state.completion);if((store.hiitSessions||[]).some(x=>x.id===state.completion.id))NATIVE.clearHiitCompletion(state.completion.id);}return state.active?state.session:null;}
    catch(e){return null;}
  }
  const s=store.hiitActive||null;
  if(s)hiitAdvanceWeb(s,Date.now());
  return store.hiitActive||null;
}
function hiitIsActive(){return !!hiitSnapshot();}
function hiitNext(s,at,skipped){
  if(s.phase==='work'&&!skipped)s.doneRounds=Math.max(s.doneRounds||0,s.round);
  const next=s.phase==='warmup'?'work':s.phase==='work'?'recovery':s.phase==='recovery'?(s.round<s.rounds?'work':'cooldown'):'done';
  if(next==='done'){
    if(Date.now()-at<1500)hiitCueWeb('done',s);
    hiitRecord({id:s.id,completedAt:at,startedAt:s.startedAt,actualSec:Math.max(0,Math.round((at-s.startedAt-(s.totalPauseMs||0))/1000)),
      rounds:s.rounds,doneRounds:s.doneRounds||0,mode:s.mode,config:hiitWebConfig(s)});
    store.hiitActive=null;persist();return;
  }
  if(next==='work'&&s.phase==='recovery')s.round++;
  s.phase=next;s.endAt=at+hiitDuration(s,next)*1000;s.remainingMs=hiitDuration(s,next)*1000;
  hiitWebCountdownKey='';
  if(Date.now()-at<1500)hiitCueWeb(next,s);
}
function hiitAdvanceWeb(s,now){
  if(s.paused)return;
  let changed=false,guard=0;
  while(store.hiitActive&&now>=s.endAt&&guard++<50){hiitNext(s,s.endAt,false);changed=true;}
  if(changed)persist();
}
function hiitWebConfig(s){return {mode:s.mode,warmup:s.warmup,work:s.work,recovery:s.recovery,rounds:s.rounds,cooldown:s.cooldown,sound:s.sound,voice:s.voice,vibrate:s.vibrate};}
function hiitRemainingMs(s){return s.paused?s.remainingMs:Math.max(0,s.endAt-Date.now());}
function hiitTotalRemainingSec(s){
  let sec=hiitRemainingMs(s)/1000;
  if(s.phase==='warmup')sec+=s.rounds*(s.work+s.recovery)+s.cooldown;
  else if(s.phase==='work')sec+=s.recovery+(s.rounds-s.round)*(s.work+s.recovery)+s.cooldown;
  else if(s.phase==='recovery')sec+=(s.rounds-s.round)*(s.work+s.recovery)+s.cooldown;
  return sec;
}
function hiitOverallProgress(s){
  const total=hiitPlannedSec(s),elapsed=Math.max(0,Math.min(total,total-hiitTotalRemainingSec(s)));
  return {total,elapsed,pct:total?Math.max(0,Math.min(100,Math.floor(elapsed/total*100))):100};
}
function hiitSet(key,value){
  const c=hiitConfig();
  if(key==='mode')c.mode=value==='run'?'run':'bike';
  else if(key==='sound'||key==='voice'||key==='vibrate'){c[key]=!!value;if(key==='voice'&&c.voice)c.sound=true;}
  else if(HIIT_LIMITS[key]){const [lo,hi]=HIIT_LIMITS[key];c[key]=Math.max(lo,Math.min(hi,Math.round(+value||0)));}
  store.hiitConfig=c;persist();render();
}
function hiitBeepWeb(frequency=880,duration=.15){
  try{
    hiitAudio=hiitAudio||new (window.AudioContext||window.webkitAudioContext)();
    if(hiitAudio.state==='suspended')hiitAudio.resume();
    const o=hiitAudio.createOscillator(),g=hiitAudio.createGain();
    o.type='sine';o.frequency.value=frequency;g.gain.value=.17;o.connect(g);g.connect(hiitAudio.destination);
    const at=hiitAudio.currentTime;o.start(at);o.stop(at+duration);o.onended=()=>{o.disconnect();g.disconnect();};
  }catch(e){}
}
function hiitSpeechText(phase,round){return phase==='warmup'?'준비 운동을 시작합니다. 편한 속도로 움직이며 몸을 천천히 풀어주세요.':phase==='work'?`${round}회차 빠르게. 강도는 10점 중 7에서 8. 짧은 말만 할 수 있을 만큼 속도를 올려주세요.`:phase==='recovery'?`${round}회차 회복. 강도는 10점 중 2에서 3. 편하게 대화할 수 있을 만큼 속도를 낮춰주세요.`:phase==='cooldown'?'마무리 운동을 시작합니다. 강도를 낮추고 편하게 움직여주세요.':'운동을 완료했습니다. 수고하셨어요. 천천히 호흡을 고르세요.';}
function hiitSpeakWeb(text){
  if(!window.speechSynthesis||!window.SpeechSynthesisUtterance)return false;
  try{const u=new SpeechSynthesisUtterance(text);u.lang='ko-KR';u.rate=1.05;
    const korean=speechSynthesis.getVoices().find(v=>v.lang.toLowerCase().startsWith('ko'));
    if(korean)u.voice=korean;
    speechSynthesis.cancel();speechSynthesis.speak(u);return true;
  }catch(e){return false;}
}
function hiitCueWeb(phase,s){
  const key=`${s.id}:${phase}:${s.round}:${s.endAt}`;if(hiitWebCueKey===key)return;hiitWebCueKey=key;
  if(s.sound&&(!s.voice||!hiitSpeakWeb(hiitSpeechText(phase,s.round)))){
    if(phase==='work'){hiitBeepWeb(1040,.55);setTimeout(()=>hiitBeepWeb(1040,.55),700);}
    else hiitBeepWeb(phase==='done'?1040:660,phase==='done'?1.4:.9);
  }
  if(s.vibrate&&navigator.vibrate)navigator.vibrate(phase==='work'||phase==='done'?[300,120,300]:[550]);
}
function hiitTestCue(){
  const c=hiitConfig();
  if(hiitNativeSupported()){
    if(typeof NATIVE.testHiitVoiceCue==='function')NATIVE.testHiitVoiceCue(!!c.sound,!!c.vibrate,!!c.voice);
    else NATIVE.testHiitCue(!!c.sound,!!c.vibrate);
  }
  else hiitCueWeb('work',Object.assign({id:'test',round:1,endAt:Date.now()},c));
  flashSaved('안내·진동 테스트');
}
function startHiit(){
  if(curDate!==today()){curDate=today();render();return;}
  if(hiitIsActive())return;
  const c=hiitConfig(),id=`${Date.now()}-${Math.random().toString(36).slice(2,8)}`;
  if(tEnd)stopTimer();
  if(hiitNativeSupported()){
    try{NATIVE.startHiit(JSON.stringify(Object.assign({id},c)));}
    catch(e){alert('HIIT 타이머를 시작하지 못했어요. 앱 알림 권한을 확인해 주세요.');return;}
    setTimeout(()=>render(),350);
  }else{
    const now=Date.now();store.hiitActive=Object.assign({id,startedAt:now,phase:'warmup',round:1,
      endAt:now+c.warmup*1000,remainingMs:c.warmup*1000,paused:false,pausedAt:0,totalPauseMs:0,doneRounds:0},c);
    persist();if(c.warmup)hiitCueWeb('warmup',store.hiitActive);hiitAdvanceWeb(store.hiitActive,now);render();
  }
}
function hiitControl(action){
  const s=hiitSnapshot();if(!s)return;
  if(action==='stop'&&!confirm('HIIT를 종료할까요? 진행 중인 기록은 저장되지 않아요.'))return;
  if(hiitNativeSupported()){
    NATIVE.controlHiit(action);setTimeout(()=>render(),220);return;
  }
  const now=Date.now();
  if(action==='pause'&&!s.paused){hiitAdvanceWeb(s,now);if(!store.hiitActive)return;s.remainingMs=Math.max(0,s.endAt-now);s.pausedAt=now;s.paused=true;}
  else if(action==='resume'&&s.paused){s.totalPauseMs+=(now-s.pausedAt);s.endAt=now+s.remainingMs;s.pausedAt=0;s.paused=false;}
  else if(action==='skip'){
    if(s.paused){s.totalPauseMs+=(now-s.pausedAt);s.pausedAt=0;s.paused=false;}
    else hiitAdvanceWeb(s,now);
    if(store.hiitActive)hiitNext(s,now,true);
  }else if(action==='stop')store.hiitActive=null;
  persist();render();
}
function hiitDelete(id){
  if(!confirm('이 HIIT 기록을 삭제할까요?'))return;
  store.hiitSessions=(store.hiitSessions||[]).filter(x=>x.id!==id);persist();render();
}
function hiitPhaseLabel(phase){return ({warmup:'준비 운동',work:'빠르게',recovery:'천천히 회복',cooldown:'마무리'})[phase]||'준비 운동';}
function hiitStateKey(s){return s?`${s.id}:${s.phase}:${s.round}:${!!s.paused}`:'';}
function hiitHistory(iso){
  const entries=hiitSessionsOn(iso);
  if(!entries.length)return '<div class="muted" style="padding:8px 2px">이 날짜의 HIIT 기록이 없어요.</div>';
  return entries.map(x=>`<div class="hiit-history-row"><span><b>${x.mode==='run'?'러닝':'실내 자전거'} · ${x.doneRounds}/${x.rounds}회</b><small>${new Date(x.completedAt).toLocaleTimeString('ko-KR',{hour:'numeric',minute:'2-digit'})} 완료 · ${hiitFmt(x.actualSec)}</small></span><button class="btn ghost small" onclick="hiitDelete('${x.id}')">삭제</button></div>`).join('');
}
function renderHiit(){
  const s=hiitSnapshot(),c=hiitConfig(),isToday=curDate===today();hiitUiKey=hiitStateKey(s);
  const header=`<section class="dayhead hiit-head"><div class="dh-top"><span class="kicker"><i></i>HIIT · 인터벌</span><label class="datebtn">${isToday?'오늘':dayLabel(curDate)}<input type="date" value="${curDate}" onchange="curDate=this.value||today();render()"></label></div><h2>한 번의 러닝을 HIIT로</h2><div class="dh-meta">주 1회부터 · 30초 빠르게 + 90초 천천히</div></section>`;
  let body;
  if(s){
    const left=hiitFmt(hiitRemainingMs(s)/1000),remaining=hiitFmt(hiitTotalRemainingSec(s));
    const pct=Math.round((1-hiitRemainingMs(s)/(hiitDuration(s,s.phase)*1000||1))*100);
    const overall=hiitOverallProgress(s);
    body=`<section class="card hiit-live ${s.phase}">
      <div class="hiit-overall"><div class="hiit-overall-meta"><span>전체 운동 진행</span><b id="hiitOverallText">${overall.pct}% · ${hiitFmt(overall.elapsed)} / ${hiitFmt(overall.total)}</b></div><div id="hiitOverallBar" class="hiit-overall-bar" role="progressbar" aria-label="HIIT 전체 진행률" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${overall.pct}"><span id="hiitOverallFill" style="width:${overall.pct}%"></span></div></div>
      <button class="btn primary big hiit-pause" onclick="hiitControl('${s.paused?'resume':'pause'}')">${s.paused?'운동 계속':'잠깐 멈춤'}</button>
      ${s.paused?'<p class="hiit-paused-note">타이머가 멈췄어요. 준비되면 운동 계속을 누르세요.</p>':''}
      <div class="hiit-eyebrow">${s.paused?'잠깐 멈춤 · ':''}${s.mode==='run'?'러닝':'실내 자전거'} · ${s.round}/${s.rounds}회</div><h2 id="hiitPhase">${hiitPhaseLabel(s.phase)}</h2><div id="hiitRemaining" class="hiit-clock">${left}</div>
      <div class="hiit-phase-label">현재 구간</div><div class="hiit-progress"><span id="hiitProgress" style="width:${Math.max(0,Math.min(100,pct))}%"></span></div>
      <div class="hiit-remaining">전체 남은 시간 <b id="hiitTotalRemaining">${remaining}</b> · 빠른 구간 완료 <b id="hiitDoneRounds">${s.doneRounds||0}/${s.rounds}</b></div>
      <div class="hiit-actions"><div class="hiit-secondary-actions"><button class="btn" onclick="hiitControl('skip')">다음 단계</button><button class="btn danger" onclick="hiitControl('stop')">운동 종료</button></div></div>
    </section>`;
  }else{
    const field=(label,key,unit,step=1)=>`<label class="hiit-field"><span>${label}</span><span><input type="number" inputmode="numeric" min="${HIIT_LIMITS[key][0]/(unit==='분'?60:1)}" max="${HIIT_LIMITS[key][1]/(unit==='분'?60:1)}" step="${step}" value="${unit==='분'?c[key]/60:c[key]}" onchange="hiitSet('${key}',${unit==='분'?'this.value*60':'this.value'})"><em>${unit}</em></span></label>`;
    body=`<section class="card hiit-setup"><div class="set-sec">운동 방식</div><div class="seg hiit-mode"><button class="${c.mode==='bike'?'on':''}" onclick="hiitSet('mode','bike')">실내 자전거</button><button class="${c.mode==='run'?'on':''}" onclick="hiitSet('mode','run')">러닝</button></div><div class="set-sec">인터벌 설정</div><div class="hiit-fields">${field('준비 운동','warmup','분')}${field('빠르게','work','초')}${field('천천히','recovery','초')}${field('반복 수','rounds','회')}${field('마무리','cooldown','분')}</div><div class="hiit-summary">총 <b>${hiitMinutes(hiitPlannedSec(c))}</b><small>빠른 구간 ${hiitMinutes(c.work*c.rounds)} · 마지막 회복 구간 포함</small></div><div class="hiit-options"><div class="grow"><span class="gl">단계 전환 알림음<small class="gsub">빠르게·회복 때 서로 다른 비프음</small></span><button class="sw ${c.sound?'on':''}" onclick="hiitSet('sound',${c.sound?'false':'true'})" aria-label="HIIT 알림음"></button></div><div class="grow"><span class="gl">진동<small class="gsub">구간이 바뀔 때 알려줘요</small></span><button class="sw ${c.vibrate?'on':''}" onclick="hiitSet('vibrate',${c.vibrate?'false':'true'})" aria-label="HIIT 진동"></button></div><button class="grow" onclick="hiitTestCue()"><span class="gl">알림음·진동 테스트</span><span class="gv">${ICON_CHEV}</span></button></div><p class="muted hiit-note">휴대폰 무음 모드에서는 소리가 나지 않을 수 있어요.${hiitNativeSupported()?' 화면을 잠가도 타이머와 알림이 이어져요.':' 화면을 잠그고 쓰려면 Android 앱을 최신 버전으로 업데이트해 주세요.'}</p></section>`;
  }
  if(!s){
    const voiceControl=`<div class="grow"><span class="gl">음성 안내<small class="gsub">회차와 운동 강도를 읽어줘요</small></span><button class="sw ${c.voice?'on':''}" onclick="hiitSet('voice',${c.voice?'false':'true'})" aria-label="HIIT 음성 안내"></button></div>`;
    body=body.replace('<div class="hiit-options">',`<div class="hiit-options">${voiceControl}`)
      .replace('빠르게·회복 때 서로 다른 비프음',c.voice?'음성 안내를 끄면 비프음으로 알려줘요':'빠르게·회복 때 서로 다른 비프음')
      .replace('알림음·진동 테스트','안내·진동 테스트')
      .replace('휴대폰 무음 모드에서는 소리가 나지 않을 수 있어요.','음성 안내는 미디어 볼륨, 비프음은 알림 볼륨을 사용해요. 음성이 작으면 휴대폰 미디어 볼륨을 올린 뒤 안내·진동 테스트를 눌러 보세요.');
  }
  const ready=!s?`<section class="card hiit-ready"><div class="hiit-overall"><div class="hiit-overall-meta"><span>전체 운동 진행</span><b>0% · 0:00 / ${hiitFmt(hiitPlannedSec(c))}</b></div><div class="hiit-overall-bar" role="progressbar" aria-label="HIIT 전체 진행률" aria-valuemin="0" aria-valuemax="100" aria-valuenow="0"><span style="width:0%"></span></div></div>${isToday?'<button class="btn primary big hiit-start" onclick="startHiit()">HIIT 시작</button>':'<button class="btn primary big hiit-start" onclick="curDate=today();render()">오늘로 이동</button>'}<p class="hiit-ready-note">${isToday?'운동을 시작하면 이 버튼이 ‘잠깐 멈춤’으로 바뀌어요.':'HIIT는 오늘 날짜에서 시작할 수 있어요.'}</p></section>`:'';
  const guide=!s?`<section class="card hiit-guide"><h3>HIIT 이렇게 해요</h3><ol><li>아래에서 <b>운동 방식·시간·반복 수</b>를 정해요.</li><li><b>음성 안내</b>를 켜고 <b>안내·진동 테스트</b>로 소리를 확인해요. 음성은 미디어 볼륨으로 조절해요.</li><li><b>HIIT 시작</b>을 누르면 전체 진행 바가 움직이고 버튼이 <b>잠깐 멈춤</b>으로 바뀌어요. 빠른 구간은 <b>강도 7~8/10</b>, 회복은 <b>2~3/10</b>으로 움직여요. 멈췄다면 <b>운동 계속</b>으로 이어가세요.</li></ol></section>`:'';
  return `${header}${ready}${guide}${body}<section class="card hiit-history"><h3>${isToday?'오늘':'선택한 날짜'}의 HIIT 기록</h3>${hiitHistory(curDate)}</section>`;
}
function hiitTick(){
  const s=hiitSnapshot();
  if(view!=='home'||curTab!=='hiit')return;
  const key=hiitStateKey(s);
  if(key!==hiitUiKey){render();return;}
  if(!s)return;
  const left=hiitRemainingMs(s),duration=hiitDuration(s,s.phase)*1000;
  const t=document.getElementById('hiitRemaining'),total=document.getElementById('hiitTotalRemaining'),bar=document.getElementById('hiitProgress');
  if(t)t.textContent=hiitFmt(left/1000);
  if(total)total.textContent=hiitFmt(hiitTotalRemainingSec(s));
  if(bar)bar.style.width=`${Math.max(0,Math.min(100,Math.round((1-left/(duration||1))*100)))}%`;
  const overall=hiitOverallProgress(s),overallText=document.getElementById('hiitOverallText'),overallBar=document.getElementById('hiitOverallBar'),overallFill=document.getElementById('hiitOverallFill');
  if(overallText)overallText.textContent=`${overall.pct}% · ${hiitFmt(overall.elapsed)} / ${hiitFmt(overall.total)}`;
  if(overallBar)overallBar.setAttribute('aria-valuenow',overall.pct);
  if(overallFill)overallFill.style.width=`${overall.pct}%`;
  if(!hiitNativeSupported()&&!s.paused&&document.visibilityState==='visible'){
    const second=Math.ceil(left/1000),key=`${s.phase}:${s.round}:${second}`;
    if(second>=1&&second<=3&&hiitWebCountdownKey!==key){hiitWebCountdownKey=key;if(s.sound)hiitBeepWeb(800,.13);}
  }
}
function openHiitFromNative(){view='home';curTab='hiit';curDate=today();render();window.scrollTo(0,0);}
setInterval(hiitTick,350);
