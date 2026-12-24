package server;

/**
 * Front-end for the Functions tab (SQL functions, operators, parser edge cases and the DRIVERS SQLParser bug
 * regressions). Injected before </body> like PagingUi. NOTE: Java text block - keep the JS free of backslashes.
 */
final class FunctionsUi {
    private FunctionsUi() {}

    static final String SNIPPET = """
<style>
.fn-cfg{display:grid;grid-template-columns:repeat(auto-fit,minmax(260px,1fr));gap:14px;padding:16px 18px}
.fn-cfg label{font-size:12px;font-weight:700;color:var(--muted);display:block;margin-bottom:4px;text-transform:uppercase;letter-spacing:.4px}
.fn-cfg select{width:100%;padding:8px 10px;border:1px solid var(--border);border-radius:8px;font-size:13px;background:var(--surface);color:var(--text)}
.fn-groups{display:flex;flex-wrap:wrap;gap:8px;padding:14px 18px}
.fn-groups label{display:flex;align-items:center;gap:8px;padding:7px 13px;border:1px solid var(--border);border-radius:999px;cursor:pointer;font-size:12.5px;font-weight:700;background:var(--surface)}
.fn-groups label.on{background:var(--surface-2);border-color:var(--text)}
.fn-wrap{max-height:560px;overflow:auto;border:1px solid var(--border);border-radius:12px;background:var(--surface)}
.fn-tbl{width:100%;border-collapse:collapse;font-size:12.5px}
.fn-tbl th{position:sticky;top:0;background:var(--surface-2);text-align:left;padding:8px 10px;border-bottom:1px solid var(--border);font-size:11px;text-transform:uppercase;letter-spacing:.4px;color:var(--muted)}
.fn-tbl td{padding:7px 10px;border-bottom:1px solid var(--border);vertical-align:top}
.fn-tbl td.q{font-family:Consolas,monospace;font-size:12px;max-width:420px;word-break:break-word}
.fn-tbl td.n{max-width:380px;word-break:break-word;color:var(--muted)}
.fn-st{display:inline-block;padding:2px 9px;border-radius:999px;font-weight:800;font-size:11px}
.fn-st.p{background:#dcfce7;color:#166534}.fn-st.w{background:#fef9c3;color:#854d0e}.fn-st.f{background:#fee2e2;color:#991b1b}
.fn-sum{display:flex;gap:14px;flex-wrap:wrap;margin:0 0 12px}
</style>
<script>
(function(){
  var fn={groups:[],sel:new Set(),table:'',jobId:null,results:[],from:0,running:false,total:0,progress:0,status:'',timer:null};
  window.fn=fn;

  var hdr=document.querySelector('header');
  var b=document.createElement('button');
  b.className='btn btn-ghost btn-sm'; b.id='fnBtn'; b.innerHTML='&#402; Functions';
  b.onclick=function(){showFunctions();};
  hdr.insertBefore(b, hdr.querySelector('button[onclick="showCfg()"]'));

  window.showFunctions=async function(){
    view='functions'; activeId=null; shell();
    $('crumbs').innerHTML='<span class="cb" onclick="showObjects()">Objects</span><span class="sep">&#8250;</span><span class="cb cur">Functions</span>';
    if(!fn.groups.length){
      var m=await api('GET','/api/functions/meta'); fn.groups=m.groups||[];
      fn.groups.forEach(function(g){fn.sel.add(g.name);});
    }
    renderFn();
  };

  function renderFn(){
    var st=$('stage'); st.className='stage';
    var h='<div class="page-head"><h1>Functions &amp; SQL parser</h1><div class="sub">Runs once on one table (SQL engine behaviour is the same for every object): math / string / date / cast / CASE functions, operators, parser edge cases and the regression queries from the DRIVERS Core Code - SQLParser bugs. Read-only.</div></div>';
    h+='<div class="panel"><div class="panel-hd"><span class="t">Run against</span></div><div class="fn-cfg"><div><label>Table / view</label><select id="fnTable"><option value="">-- pick a table --</option>';
    allTables.forEach(function(t){h+='<option value="'+esc(t.name)+'"'+(fn.table===t.name?' selected':'')+'>'+esc(t.name)+'</option>';});
    h+='</select></div><div><label>AI comments</label><label style="text-transform:none;font-size:13px;font-weight:600"><input type="checkbox" id="fnAi" checked> Claude comments only on FAIL / WARN, type or mapping mismatches and client-side filtering of declared-filterable columns</label></div></div></div>';
    h+='<div class="panel"><div class="panel-hd"><span class="t">Test groups &mdash; <span id="fnCnt"></span></span>'
      +'<button class="btn btn-ghost btn-sm" data-fnact="all">All</button><button class="btn btn-ghost btn-sm" data-fnact="none">None</button><button class="btn btn-ghost btn-sm" data-fnact="jira">Jira bugs only</button></div><div class="fn-groups" id="fnGroups"></div></div>';
    h+='<div class="actionbar"><button class="btn btn-exec btn-lg" id="fnRun" data-fnact="run">&#9654; Run Functions</button>'
      +'<button class="btn btn-danger btn-lg hidden" id="fnStop" data-fnact="stop">Stop</button>'
      +'<div class="grow"></div><span class="qcount" id="fnProg"></span>'
      +'<button class="btn btn-ghost btn-lg hidden" id="fnExp" data-fnact="export">&#128190; Export Excel</button></div>';
    h+='<div id="fnRes" style="margin-top:12px"></div>';
    st.innerHTML=h; renderGroups(); renderRes(); progress();
  }

  function renderGroups(){
    var el=$('fnGroups'); if(!el) return;
    var h='';
    fn.groups.forEach(function(g){
      h+='<label class="'+(fn.sel.has(g.name)?'on':'')+'"><input type="checkbox" data-fng="'+esc(g.name)+'"'+(fn.sel.has(g.name)?' checked':'')+'>'+esc(g.name)+' ('+g.count+')</label>';
    });
    el.innerHTML=h;
    var c=$('fnCnt'); if(c) c.textContent=fn.sel.size+' of '+fn.groups.length+' selected';
  }

  function badge(s){var c=s==='PASS'?'p':s==='FAIL'?'f':'w'; return '<span class="fn-st '+c+'">'+esc(s)+'</span>';}

  window.fnToggle=function(st,on){fn.show=fn.show||{PASS:true,WARN:true,FAIL:true};fn.show[st]=on;renderRes();};
  function renderRes(){
    var el=$('fnRes'); if(!el) return;
    if(!fn.results.length&&!fn.running){el.innerHTML='';return;}
    var cnt={PASS:0,WARN:0,FAIL:0};
    fn.results.forEach(function(r){cnt[r.status]=(cnt[r.status]||0)+1;});
    fn.show=fn.show||{PASS:true,WARN:true,FAIL:true};
    function chk(s){return '<label style="cursor:pointer;display:inline-flex;align-items:center;gap:6px"><input type="checkbox" '+(fn.show[s]?'checked':'')+' onchange="fnToggle(\\''+s+'\\',this.checked)">'+badge(s)+' <b>'+cnt[s]+'</b></label>';}
    var h='<div class="fn-sum" style="display:flex;gap:18px;align-items:center">'+chk('PASS')+chk('WARN')+chk('FAIL')+'</div>';
    h+='<div class="fn-wrap"><table class="fn-tbl"><thead><tr><th>Group</th><th>Test case</th><th>Query</th><th>Status</th><th>Result</th><th>Comments</th><th>AI Comments</th><th>Jira</th></tr></thead><tbody>';
    fn.results.forEach(function(r){
      if(fn.show[r.status]===false) return;
      h+='<tr><td>'+esc(r.group)+'</td><td>'+esc(r.name)+'</td><td class="q">'+esc(r.query)+'</td><td>'+badge(r.status)+'</td><td class="n">'+esc(r.result)+'</td><td class="n">'+esc(r.comments)+'</td><td class="n">'+esc(r.ai)+'</td><td>'+esc(r.ref)+'</td></tr>';
    });
    el.innerHTML=h+'</tbody></table></div>';
  }

  function progress(){
    var p=$('fnProg'); if(!p) return;
    p.textContent=fn.running?('Running '+fn.progress+'/'+fn.total):(fn.status==='done'?('Done - '+fn.progress+' case(s)'):(fn.status==='cancelled'?'Stopped':''));
    var r=$('fnRun'); if(r) r.disabled=fn.running;
    var s=$('fnStop'); if(s) s.classList.toggle('hidden',!fn.running);
    var e=$('fnExp'); if(e) e.classList.toggle('hidden',!fn.jobId);
  }

  async function run(){
    var t=$('fnTable').value; if(!t){alert('Pick a table first');return;}
    fn.table=t;
    if(!fn.sel.size){alert('Select at least one group');return;}
    var r=await api('POST','/api/functions/start',{table:t,groups:Array.from(fn.sel),ai:$('fnAi').checked?'true':'false'});
    if(r.error){alert(r.error);return;}
    fn.jobId=r.jobId; fn.results=[]; fn.from=0; fn.running=true; fn.total=r.total; fn.progress=0; fn.status='running';
    renderRes(); progress(); poll();
  }

  async function poll(){
    if(!fn.jobId) return;
    var j=await api('GET','/api/functions/job?id='+fn.jobId+'&from='+fn.from);
    if(j.results){j.results.forEach(function(x){fn.results.push(x);}); fn.from=j.next;}
    fn.progress=j.progress; fn.total=j.total; fn.status=j.status; fn.running=(j.status==='running');
    renderRes(); progress();
    if(fn.running) fn.timer=setTimeout(poll,1200);
    else if(j.status==='error') alert(j.error||'Functions run failed');
  }

  document.addEventListener('change',function(e){
    var t=e.target; if(!t||!t.dataset) return;
    if(t.dataset.fng!==undefined){ if(t.checked) fn.sel.add(t.dataset.fng); else fn.sel.delete(t.dataset.fng); renderGroups(); }
    if(t.id==='fnTable') fn.table=t.value;
  });
  document.addEventListener('click',function(e){
    var el=e.target.closest?e.target.closest('[data-fnact]'):null; if(!el) return;
    var a=el.dataset.fnact;
    if(a==='all'){fn.groups.forEach(function(g){fn.sel.add(g.name);});}
    else if(a==='none'){fn.sel.clear();}
    else if(a==='jira'){fn.sel.clear(); fn.groups.forEach(function(g){ if(g.name.indexOf('Jira')===0) fn.sel.add(g.name); });}
    else if(a==='run'){run();return;}
    else if(a==='stop'){ if(fn.jobId) api('POST','/api/functions/cancel?id='+fn.jobId); return; }
    else if(a==='export'){ if(fn.jobId) window.location.href='/api/functions/export?id='+fn.jobId; return; }
    renderGroups();
  });
})();
</script>
""";
}
