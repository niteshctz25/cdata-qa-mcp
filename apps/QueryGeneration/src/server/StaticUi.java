package server;

/**
 * "Static Test" page: the /static-driver-testing workflow in the same UI. Pick what to run per test type, run
 * staticdriver.Suite (child JVM, see StaticApi), watch the console, download the four-sheet workbook.
 * Injected before </body> like OpsUi; reuses its op-* styles. Keep the JS free of backslashes (Java text block).
 */
final class StaticUi {
    private StaticUi() {}

    static final String SNIPPET = """
<style>
.st-types{display:flex;flex-wrap:wrap;gap:10px;padding:14px 18px}
.st-types label{display:flex;align-items:center;gap:8px;padding:8px 14px;border:1px solid var(--border);border-radius:999px;cursor:pointer;font-size:13px;font-weight:700;background:var(--surface)}
.st-types label.on{background:var(--surface-2);border-color:var(--text)}
.st-two{display:grid;grid-template-columns:repeat(auto-fit,minmax(340px,1fr));gap:14px}
.st-log{margin-top:12px;background:#0f172a;color:#e2e8f0;border-radius:12px;padding:12px 14px;font:12px/1.5 Consolas,monospace;max-height:340px;overflow:auto;white-space:pre-wrap;word-break:break-word}
.st-sum{margin:12px 0;font-size:13px}
</style>
<script>
(function(){
  var TYPES=[['select','SELECT'],['cud','CUD'],['proc','Stored Procedures'],['props','Driver Properties'],['auth','Authentication']];
  var st={types:new Set(['select']),tables:[],procs:[],props:[],sel:{select:new Set(),cud:new Set(),proc:new Set(),props:new Set()},
          q:{},help:'',job:null,from:0,lines:[],status:'',report:'',err:'',timer:null};
  var hdr=document.querySelector('header');
  var anchor=hdr.querySelector('button[onclick="showCfg()"]');
  var b=document.createElement('button');
  b.className='btn btn-ghost btn-sm'; b.textContent='Static Test';
  b.onclick=function(){openStatic();};
  hdr.insertBefore(b,anchor);
  function form(o){return Object.keys(o).map(function(k){return encodeURIComponent(k)+'='+encodeURIComponent(o[k]);}).join('&');}
  async function post(path,o){
    var r=await fetch('/api/static/'+path,{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:form(o||{})});
    return r.json();
  }
  async function ops(o){
    var r=await fetch('/api/ops/list',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:form(o)});
    return r.json();
  }
  async function openStatic(){
    view='static'; activeId=null; shell();
    $('crumbs').innerHTML='<span class="cb" onclick="showObjects()">Objects</span><span class="sep">&#8250;</span><span class="cb cur">Static Test</span>';
    st.err=''; render();
    try{
      var t=await (await fetch('/api/tables')).json(); st.tables=(t.tables||[]).map(function(x){return {name:x.name,info:(x.isView?'view, ':'table, ')+x.columnCount+' cols'};});
      var p=await ops({kind:'procs'}); if(p.error){st.err=p.error;} st.procs=p.items||[];
      var r=await ops({kind:'props',help:st.help}); if(!r.error){st.props=r.items||[]; st.help=r.help||st.help;}
    }catch(e){st.err=String(e);}
    render();
  }
  function listFor(k){return k==='select'||k==='cud'?st.tables:k==='proc'?st.procs:st.props;}
  function render(){
    var s=$('stage'); s.className='stage';
    var h='<div class="page-head"><h1>Static Driver Test</h1><div class="sub">SELECT (filters, server/client side, query slicing, JOINs), CUD, stored procedures, authentication and driver properties. One workbook with four sheets is written to Downloads.</div></div>';
    h+='<div class="panel"><div class="panel-hd"><span class="t">Test types</span></div><div class="st-types">';
    TYPES.forEach(function(t){h+='<label class="'+(st.types.has(t[0])?'on':'')+'"><input type="checkbox" data-sty="'+t[0]+'"'+(st.types.has(t[0])?' checked':'')+'>'+t[1]+'</label>';});
    h+='</div>'+(st.err?'<div class="op-warn">'+esc(st.err)+'</div>':'')+'</div>';
    h+='<div class="st-two">';
    TYPES.forEach(function(t){ if(t[0]!=='auth'&&t[0]!=='datamodel'&&st.types.has(t[0])) h+=picker(t[0],t[1]); });
    h+='</div>';
    if(st.types.has('proc')) h+='<div class="panel"><div class="panel-hd"><span class="t">Procedure options</span></div><div class="op-cfg">'
      +'<div><label>Parameter values (optional)</label><input id="stVals" placeholder="Id=abc123,Proc.Param=value"></div>'
      +'<div><label>Include OAuth/token procedures</label><input id="stAuthP" value="false"></div></div></div>';
    if(st.types.has('cud')) h+='<div class="panel"><div class="panel-hd"><span class="t">CUD safety</span></div><div class="op-cfg">'
      +'<div><label>TEST account name (confirm)</label><input id="stConfirm" placeholder="type the test account"></div>'
      +'<div><label>Run tag</label><input id="stTag" value="R1"></div>'
      +'<div><label>Seeds (Table.Col=value,...)</label><input id="stSeed"></div>'
      +'<div><label>Cleanup created rows</label><input id="stClean" value="true"></div></div>'
      +'<div class="op-warn">CUD CREATES, UPDATES and DELETES rows in the connected account. Never run it against production.</div></div>';
    h+='<div class="actionbar"><button class="btn btn-exec btn-lg" id="stRun" data-stact="run">&#9654; Run</button>'
      +'<button class="btn btn-ghost btn-lg hidden" id="stCancel" data-stact="cancel">Cancel</button>'
      +'<div class="grow"></div><span class="qcount" id="stProg"></span>'
      +'<button class="btn btn-ghost btn-lg hidden" id="stDl" data-stact="dl">&#128190; Download workbook</button></div><div id="stOut"></div>';
    s.innerHTML=h;
    TYPES.forEach(function(t){ if(t[0]!=='auth'&&t[0]!=='datamodel'&&st.types.has(t[0])) fill(t[0]); });
    out(); prog();
  }
  function picker(k,title){
    var many=k==='select'||k==='cud';
    return '<div class="panel"><div class="panel-hd"><span class="t">'+title+' &mdash; <span id="stCnt_'+k+'"></span></span>'
      +'<input class="search" data-stq="'+k+'" style="max-width:200px;margin:0" placeholder="Search..." value="'+esc(st.q[k]||'')+'" autocomplete="off">'
      +'<button class="btn btn-ghost btn-sm" data-stact="all" data-k="'+k+'">All shown</button>'
      +'<button class="btn btn-ghost btn-sm" data-stact="none" data-k="'+k+'">None</button></div>'
      +'<div class="op-grid" id="stList_'+k+'"></div></div>';
  }
  function vis(k){var q=(st.q[k]||'').toLowerCase();return listFor(k).filter(function(i){return !q||i.name.toLowerCase().indexOf(q)>=0;});}
  function fill(k){
    var el=$('stList_'+k); if(!el) return;
    var h='',n=0;
    vis(k).forEach(function(i){
      n++;
      var extra='';
      if(k==='proc'&&i.params){var rq=[];i.params.forEach(function(p){if(p.required)rq.push(p.name);}); extra='<div class="op-par"><span class="op-k">Required:</span> '+(rq.length?esc(rq.join(', ')):'-')+'</div>';}
      h+='<div class="op-row"><label><span class="op-no">'+n+'.</span><input type="checkbox" data-sti="'+k+'" data-v="'+esc(i.name)+'"'+(st.sel[k].has(i.name)?' checked':'')+'><b>'+esc(i.name)+'</b>'
        +(i.info?' <span class="op-info">'+esc(i.info)+'</span>':'')+'</label>'+extra+'</div>';
    });
    el.innerHTML=h||'<div class="empty" style="padding:20px"><p>Nothing found.</p></div>';
    cnt(k);
  }
  function cnt(k){var c=$('stCnt_'+k); if(c) c.textContent=st.sel[k].size+' of '+listFor(k).length+' selected';}
  function out(){
    var el=$('stOut'); if(!el) return;
    if(!st.job){el.innerHTML='';return;}
    var h='';
    if(st.status==='error') h+='<div class="op-warn">'+esc(st.err||'Run failed')+'</div>';
    var sum=st.lines.filter(function(l){return /total=/.test(l);});
    if(sum.length) h+='<div class="st-sum"><b>'+sum.map(esc).join('<br>')+'</b></div>';
    h+='<div class="st-log" id="stLog">'+esc(st.lines.join(String.fromCharCode(10)))+'</div>';
    el.innerHTML=h;
    var lg=$('stLog'); if(lg) lg.scrollTop=lg.scrollHeight;
  }
  function prog(){
    var r=st.status==='running';
    var p=$('stProg'); if(p) p.textContent=r?'Running... '+st.lines.length+' line(s)':(st.status==='done'?'Done':(st.status==='cancelled'?'Cancelled':''));
    var a=$('stRun'); if(a) a.disabled=r;
    var c=$('stCancel'); if(c) c.classList.toggle('hidden',!r);
    var d=$('stDl'); if(d) d.classList.toggle('hidden',!(st.status==='done'&&st.report));
  }
  function arr(k){return Array.from(st.sel[k]).join(',');}
  async function run(){
    var o={types:Array.from(st.types).join(','),help:st.help};
    if(st.types.has('select')) o.tables=arr('select');
    if(st.types.has('cud')){
      o.cudTables=arr('cud'); o.confirm=$('stConfirm').value.trim(); o.tag=$('stTag').value; o.seed=$('stSeed').value; o.cleanup=$('stClean').value;
      if(!o.confirm){alert('Type the TEST account name to confirm writes.');return;}
      if(!window.confirm('CUD will write to account: '+o.confirm+'. Continue?')) return;
    }
    if(st.types.has('proc')){o.procs=arr('proc'); o.values=$('stVals').value; o.auth=$('stAuthP').value;}
    if(st.types.has('props')) o.props=arr('props');
    var r=await post('start',o);
    if(r.error){alert(r.error);return;}
    st.job=r.jobId; st.from=0; st.lines=[]; st.status='running'; st.report=''; st.err=''; out(); prog(); poll();
  }
  async function poll(){
    var r=await fetch('/api/static/job?id='+st.job+'&from='+st.from); var j=await r.json();
    if(j.lines){j.lines.forEach(function(x){st.lines.push(x);}); st.from=j.next;}
    st.status=j.status; st.report=j.report||''; st.err=j.error||'';
    out(); prog();
    if(st.status==='running') st.timer=setTimeout(poll,1500);
  }
  document.addEventListener('change',function(e){
    var t=e.target; if(!t||!t.dataset) return;
    if(t.dataset.sty){ if(t.checked) st.types.add(t.dataset.sty); else st.types.delete(t.dataset.sty); render(); return; }
    if(t.dataset.sti){ var k=t.dataset.sti; if(t.checked) st.sel[k].add(t.dataset.v); else st.sel[k].delete(t.dataset.v); cnt(k); }
  });
  document.addEventListener('input',function(e){ var t=e.target; if(t&&t.dataset&&t.dataset.stq){ st.q[t.dataset.stq]=t.value; fill(t.dataset.stq); } });
  document.addEventListener('click',function(e){
    var el=e.target.closest?e.target.closest('[data-stact]'):null; if(!el) return;
    var a=el.dataset.stact,k=el.dataset.k;
    if(a==='all'){vis(k).forEach(function(i){st.sel[k].add(i.name);}); fill(k);}
    else if(a==='none'){st.sel[k].clear(); fill(k);}
    else if(a==='run') run();
    else if(a==='cancel') post('cancel',{id:st.job});
    else if(a==='dl'&&st.job) window.location.href='/api/static/download?id='+st.job;
  });
})();
</script>
""";
}
