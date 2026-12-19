package server;

/**
 * Front-end for the Pagination section. Injected into the main page just before </body>
 * so the (very large) MAIN_HTML text block stays untouched. Uses only globals defined by the
 * main script (allTables, view, activeId, shell, $, api, esc, showObjects).
 * NOTE: this is a Java text block — keep the JS free of backslashes.
 */
final class PagingUi {
    private PagingUi() {}

    static final String SNIPPET = """
<style>
.pg-grid{max-height:360px;overflow-y:auto;padding:6px}
.pg-cfg{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:14px;padding:16px 18px}
.pg-cfg label{font-size:12px;font-weight:700;color:var(--muted);display:block;margin-bottom:4px;text-transform:uppercase;letter-spacing:.4px}
.pg-cfg input{width:100%;padding:8px 10px;border:1px solid var(--border);border-radius:8px;font-size:13px;background:var(--surface);color:var(--text)}
.pg-cfg .hint{font-size:11px;color:var(--muted);margin-top:3px;text-transform:none;letter-spacing:0;font-weight:500}
.pg-tbl{width:100%;border-collapse:collapse;font-size:12.5px}
.pg-tbl th{position:sticky;top:0;background:var(--surface-2);text-align:left;padding:8px 10px;border-bottom:1px solid var(--border);font-size:11px;text-transform:uppercase;letter-spacing:.4px;color:var(--muted)}
.pg-tbl td{padding:7px 10px;border-bottom:1px solid var(--border);vertical-align:top}
.pg-tbl td.q{font-family:Consolas,monospace;font-size:12px;max-width:380px;word-break:break-word}
.pg-tbl td.n{max-width:420px;word-break:break-word;color:var(--muted)}
.pg-st{display:inline-block;padding:2px 9px;border-radius:999px;font-weight:800;font-size:11px;white-space:nowrap}
.pg-st.p{background:#dcfce7;color:#166534}.pg-st.d{background:#ecfccb;color:#3f6212}.pg-st.x{background:#e0f2fe;color:#075985}
.pg-st.f{background:#fee2e2;color:#991b1b}.pg-st.u{background:#e5e7eb;color:#374151}
.pg-wrap{max-height:520px;overflow:auto;border:1px solid var(--border);border-radius:12px;background:var(--surface)}
.pg-sum{display:flex;gap:10px;flex-wrap:wrap;margin:0 0 12px}
</style>
<script>
(function(){
  var pg={sel:new Set(),q:'',cfg:{pageSizes:'8',small:'3',big:'',derived:''},jobId:null,results:[],from:0,timer:null,running:false,total:0,progress:0,current:'',status:''};
  window.pg=pg;

  var hdr=document.querySelector('header');
  var b=document.createElement('button');
  b.className='btn btn-ghost btn-sm'; b.id='pgBtn'; b.innerHTML='&#8645; Pagination';
  b.onclick=function(){showPagination();};
  hdr.insertBefore(b, hdr.querySelector('button[onclick="showCfg()"]'));

  window.showPagination=function(){
    view='pagination'; activeId=null; shell();
    $('crumbs').innerHTML='<span class="cb" onclick="showObjects()">Objects</span><span class="sep">&#8250;</span><span class="cb cur">Pagination</span>';
    renderPaging();
  };

  function visible(){
    var q=pg.q.toLowerCase().trim();
    return allTables.filter(function(t){return !q||t.name.toLowerCase().indexOf(q)>=0;});
  }

  function renderPaging(){
    var st=$('stage'); st.className='stage';
    if(!allTables.length){
      st.innerHTML='<div class="page-head"><h1>Pagination Testing</h1><div class="sub">Connect first &mdash; every object in sys_tables will be listed here</div></div>'
        +'<div class="empty"><div class="eic">&#128193;</div><p>No objects yet &mdash; click <b>Connect</b> or <b>Configure</b>.</p></div>';
      return;
    }
    var h='<div class="page-head"><h1>Pagination Testing</h1><div class="sub">Select the objects to test PageSize / LIMIT / OFFSET / cursor paging. Read-only SELECTs; every query runs on its own connection and log so request counts are exact.</div></div>';
    h+='<div class="panel"><div class="panel-hd"><span class="t">Settings</span></div><div class="pg-cfg">'
      +'<div><label>PageSize(s)</label><input id="pgPs" value="'+esc(pg.cfg.pageSizes)+'"><div class="hint">Comma separated, e.g. 8 or 8,100</div></div>'
      +'<div><label>Small PageSize</label><input id="pgSmall" value="'+esc(pg.cfg.small)+'"><div class="hint">Also used for objects that fit in one page so cursor paging is exercised (0 = off)</div></div>'
      +'<div><label>Big PageSize / API max</label><input id="pgBig" value="'+esc(pg.cfg.big)+'" placeholder="e.g. 500"><div class="hint">Added for objects larger than a page; LIMIT queries must still send the smaller per_page</div></div>'
      +'<div><label>Derived / flattened views</label><input id="pgDer" value="'+esc(pg.cfg.derived)+'" placeholder="comma separated names"><div class="hint">Paging runs over parent records, so request counts are not enforced for these</div></div>'
      +'</div></div>';
    h+='<div class="panel"><div class="panel-hd"><span class="t">Objects (all of sys_tables) &mdash; <span id="pgSelCnt"></span></span>'
      +'<input class="search" id="pgSearch" style="max-width:240px;margin:0" placeholder="Search..." value="'+esc(pg.q)+'" autocomplete="off">'
      +'<button class="btn btn-ghost btn-sm" data-pgact="all">All shown</button>'
      +'<button class="btn btn-ghost btn-sm" data-pgact="none">None</button>'
      +'<button class="btn btn-ghost btn-sm" data-pgact="tables">Tables</button>'
      +'<button class="btn btn-ghost btn-sm" data-pgact="views">Views</button></div>'
      +'<div class="pg-grid" id="pgList"></div></div>';
    h+='<div class="actionbar"><button class="btn btn-exec btn-lg" id="pgRun" data-pgact="run">&#9654; Test Pagination</button>'
      +'<button class="btn btn-danger btn-lg hidden" id="pgStop" data-pgact="stop">Stop</button>'
      +'<div class="grow"></div><span class="qcount" id="pgProg"></span>'
      +'<button class="btn btn-ghost btn-lg hidden" id="pgExp" data-pgact="export">&#128190; Export Excel</button></div>';
    h+='<div id="pgRes" style="margin-top:12px"></div>';
    st.innerHTML=h;
    renderList(); renderResults();
  }

  function renderList(){
    var el=$('pgList'); if(!el) return;
    var h='';
    visible().forEach(function(t){
      h+='<label class="col-item"><input type="checkbox" data-pg="'+esc(t.name)+'"'+(pg.sel.has(t.name)?' checked':'')+'>'
        +'<span class="cn">'+esc(t.name)+'</span><span class="tags"><span class="tag tp">'+(t.isView?'VIEW':'TABLE')+'</span>'
        +(t.dynamic?'<span class="tag dyn">dynamic</span>':'')+'</span></label>';
    });
    el.innerHTML=h||'<div class="empty" style="padding:20px"><p>No objects match.</p></div>';
    var c=$('pgSelCnt'); if(c) c.textContent=pg.sel.size+' of '+allTables.length+' selected';
  }

  function badge(s){
    var c=s==='Pass'?'p':s==='Pass (derived view)'?'d':s==='Pass (paging not exercised)'?'x':s==='Fail'?'f':'u';
    return '<span class="pg-st '+c+'">'+esc(s)+'</span>';
  }

  function renderResults(){
    var el=$('pgRes'); if(!el) return;
    if(!pg.results.length && !pg.running){ el.innerHTML=''; return; }
    var cnt={};
    pg.results.forEach(function(r){cnt[r.status]=(cnt[r.status]||0)+1;});
    var h='<div class="pg-sum">';
    ['Pass','Pass (derived view)','Pass (paging not exercised)','Fail','Not tested'].forEach(function(s){ h+=badge(s)+' <b style="margin-right:12px">'+(cnt[s]||0)+'</b>'; });
    h+='</div><div class="pg-wrap"><table class="pg-tbl"><thead><tr><th>Table/View</th><th>Query</th><th>PS</th><th>Status</th><th>Rows exp / got</th><th>per_page exp / obs</th><th>Requests exp / obs</th><th>Cursor</th><th>Notes</th></tr></thead><tbody>';
    pg.results.forEach(function(r){
      h+='<tr><td>'+esc(r.object)+'</td><td class="q">'+esc(r.query)+'</td><td>'+(r.pageSize||'')+'</td><td>'+badge(r.status)+'</td>'
        +'<td>'+esc(r.expectedRows)+' / '+esc(r.returnedRows)+'</td><td>'+esc(r.expectedPerPage)+' / '+esc(r.observedPerPage)+'</td>'
        +'<td>'+esc(r.expectedRequests)+' / '+esc(r.observedRequests)+'</td><td>'+esc(r.cursorRequests)+'</td><td class="n">'+esc(r.notes)+'</td></tr>';
    });
    h+='</tbody></table></div>';
    el.innerHTML=h;
  }

  function progress(){
    var p=$('pgProg'); if(!p) return;
    p.textContent=pg.running?('Testing '+pg.progress+'/'+pg.total+(pg.current?' \\u2014 '+pg.current:'')):(pg.status==='done'?('Done \\u2014 '+pg.total+' object(s)'):(pg.status==='cancelled'?'Stopped':''));
    $('pgRun').disabled=pg.running; var s=$('pgStop'); if(s) s.classList.toggle('hidden',!pg.running);
    var e=$('pgExp'); if(e) e.classList.toggle('hidden',!pg.jobId);
  }

  function readCfg(){
    pg.cfg.pageSizes=$('pgPs').value.trim()||'8'; pg.cfg.small=$('pgSmall').value.trim(); pg.cfg.big=$('pgBig').value.trim(); pg.cfg.derived=$('pgDer').value.trim();
  }

  async function run(){
    readCfg();
    var objs=Array.from(pg.sel);
    if(!objs.length){alert('Select at least one object'); return;}
    var r=await api('POST','/api/pagination/start',{objects:objs,pageSizes:pg.cfg.pageSizes,smallPageSize:pg.cfg.small,bigPageSize:pg.cfg.big,derived:pg.cfg.derived});
    if(r.error){alert(r.error); return;}
    pg.jobId=r.jobId; pg.results=[]; pg.from=0; pg.running=true; pg.total=r.total; pg.progress=0; pg.status='running';
    renderResults(); progress(); poll();
  }

  async function poll(){
    if(!pg.jobId) return;
    var j=await api('GET','/api/pagination/job?id='+pg.jobId+'&from='+pg.from);
    if(j.results){ j.results.forEach(function(r){pg.results.push(r);}); pg.from=j.next; }
    pg.progress=j.progress; pg.total=j.total; pg.current=j.current||''; pg.status=j.status;
    pg.running=(j.status==='running');
    renderResults(); progress();
    if(pg.running) pg.timer=setTimeout(poll,1500);
  }

  document.addEventListener('change',function(e){
    var t=e.target; if(!t||!t.dataset||t.dataset.pg===undefined) return;
    if(t.checked) pg.sel.add(t.dataset.pg); else pg.sel.delete(t.dataset.pg);
    var c=$('pgSelCnt'); if(c) c.textContent=pg.sel.size+' of '+allTables.length+' selected';
  });
  document.addEventListener('input',function(e){
    if(e.target&&e.target.id==='pgSearch'){ pg.q=e.target.value; renderList(); }
  });
  document.addEventListener('click',function(e){
    var el=e.target.closest?e.target.closest('[data-pgact]'):null; if(!el) return;
    var a=el.dataset.pgact;
    if(a==='all') visible().forEach(function(t){pg.sel.add(t.name);});
    else if(a==='none') pg.sel.clear();
    else if(a==='tables'){ pg.sel.clear(); allTables.forEach(function(t){ if(!t.isView) pg.sel.add(t.name); }); }
    else if(a==='views'){ pg.sel.clear(); allTables.forEach(function(t){ if(t.isView) pg.sel.add(t.name); }); }
    else if(a==='run'){ run(); return; }
    else if(a==='stop'){ if(pg.jobId) api('POST','/api/pagination/cancel?id='+pg.jobId); return; }
    else if(a==='export'){ if(pg.jobId) window.location.href='/api/pagination/export?id='+pg.jobId; return; }
    renderList();
  });
})();
</script>
""";
}
