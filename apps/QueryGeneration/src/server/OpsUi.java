package server;

/** Procedures / Driver Properties / CUD pages, injected like PagingUi. Keep the JS free of backslashes. */
final class OpsUi {
    private OpsUi() {}

    static final String SNIPPET = """
<style>
.op-cfg{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:14px;padding:16px 18px}
.op-cfg label{font-size:12px;font-weight:700;color:var(--muted);display:block;margin-bottom:4px;text-transform:uppercase}
.op-cfg input{width:100%;padding:8px 10px;border:1px solid var(--border);border-radius:8px;font-size:13px;background:var(--surface);color:var(--text)}
.op-grid{max-height:520px;overflow-y:auto;padding:6px 14px}
.op-row{padding:8px 4px;border-bottom:1px solid var(--border)}
.op-row label{display:flex;align-items:center;gap:10px;cursor:pointer;font-size:14px}
.op-no{min-width:26px;color:var(--muted);font-size:12px;text-align:right}
.op-info{color:var(--muted);font-size:12px;font-weight:500}
.op-par{margin:2px 0 0 62px;font-size:12.5px;color:var(--text)}
.op-par code{font-family:Consolas,monospace}
.op-ty{color:var(--muted);font-size:11.5px}
.op-rq{font-size:10.5px;font-weight:800;padding:1px 7px;border-radius:999px}
.op-rq.r{background:#fee2e2;color:#991b1b}.op-rq.o{background:#e0f2fe;color:#075985}
.op-out{color:var(--muted)}
.op-wrap{max-height:520px;overflow:auto;border:1px solid var(--border);border-radius:12px;background:var(--surface);margin-top:12px}
.op-tbl{width:100%;border-collapse:collapse;font-size:12.5px}
.op-tbl th{position:sticky;top:0;background:var(--surface-2);text-align:left;padding:8px 10px;border-bottom:1px solid var(--border);font-size:11px;text-transform:uppercase;color:var(--muted)}
.op-tbl td{padding:7px 10px;border-bottom:1px solid var(--border);vertical-align:top;word-break:break-word;max-width:380px}
.op-st{display:inline-block;padding:2px 9px;border-radius:999px;font-weight:800;font-size:11px}
.op-st.PASS{background:#dcfce7;color:#166534}.op-st.WARN{background:#fef9c3;color:#854d0e}.op-st.FAIL{background:#fee2e2;color:#991b1b}
.op-warn{margin:12px 18px;padding:10px 12px;border-radius:8px;background:#fee2e2;color:#991b1b;font-size:12.5px;font-weight:600}
</style>
<script>
(function(){
  var TITLES={proc:'Stored Procedures',props:'Driver Properties',cud:'CUD (Insert / Update / Delete)'};
  var op={mode:'proc',items:[],sel:new Set(),q:'',help:'',job:null,from:0,results:[],running:false,timer:null,err:''};
  var hdr=document.querySelector('header');
  var anchor=hdr.querySelector('button[onclick="showCfg()"]');
  [['proc','Procedures'],['props','Driver Props'],['cud','CUD']].forEach(function(m){
    var b=document.createElement('button');
    b.className='btn btn-ghost btn-sm'; b.textContent=m[1];
    b.onclick=function(){openOps(m[0]);};
    hdr.insertBefore(b,anchor);
  });
  function form(o){return Object.keys(o).map(function(k){return encodeURIComponent(k)+'='+encodeURIComponent(o[k]);}).join('&');}
  async function post(path,o){
    var r=await fetch('/api/ops/'+path,{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:form(o)});
    return r.json();
  }
  async function openOps(mode){
    op.mode=mode; op.items=[]; op.sel=new Set(); op.job=null; op.results=[]; op.running=false; op.err='';
    view='ops'; activeId=null; shell();
    $('crumbs').innerHTML='<span class="cb" onclick="showObjects()">Objects</span><span class="sep">&#8250;</span><span class="cb cur">'+TITLES[mode]+'</span>';
    render();
    if(mode!=='cud') await loadList();
  }
  async function loadList(){
    var h=$('opHelp')?$('opHelp').value:op.help;
    var r=await post('list',{kind:op.mode==='props'?'props':'procs',help:h||''});
    if(r.error){op.err=r.error;op.items=[];} else {op.err='';op.items=r.items;op.help=r.help||h;}
    render();
  }
  function visible(){var q=op.q.toLowerCase();return op.items.filter(function(i){return !q||i.name.toLowerCase().indexOf(q)>=0;});}
  function render(){
    var st=$('stage'); st.className='stage';
    var m=op.mode;
    var h='<div class="page-head"><h1>'+TITLES[m]+'</h1><div class="sub">'
      +(m==='proc'?'Runs each .rsb procedure: no inputs, required only, each required omitted, required + optional, all inputs. Fake placeholder values are used.':
        m==='props'?'Lists every property in the driver help. Select the ones to check; each is verified against the documented type and default.':
        'Writes to the connected account. Use a TEST account only. UPDATE/DELETE only touch rows this run created.')+'</div></div>';
    h+='<div class="panel"><div class="panel-hd"><span class="t">Settings</span></div><div class="op-cfg">';
    if(m!=='cud') h+='<div><label>help.htm path</label><input id="opHelp" value="'+esc(op.help)+'" placeholder="auto-detected"></div>';
    if(m==='proc') h+='<div><label>Include auth procedures</label><input id="opAuth" value="false"></div>'
      +'<div><label>Parameter values (optional)</label><input id="opVals" placeholder="Id=abc123,Proc.Param=value"></div>';
    if(m==='cud'){
      h+='<div><label>TEST account name (confirm)</label><input id="opConfirm" placeholder="type the test account"></div>'
        +'<div><label>Run tag</label><input id="opTag" value="R1"></div>'
        +'<div><label>Seeds (Table.Col=value,...)</label><input id="opSeed"></div>'
        +'<div><label>Cleanup created rows</label><input id="opClean" value="true"></div>'
        +'<div><label>Tables (blank = all)</label><input id="opItems" placeholder="A,B"></div>';
    }
    h+='</div>'+(m==='cud'?'<div class="op-warn">This will CREATE, UPDATE and DELETE rows in the connected account. Never run it against production.</div>':'')
      +(op.err?'<div class="op-warn">'+esc(op.err)+'</div>':'')+'</div>';
    if(m!=='cud'){
      h+='<div class="panel"><div class="panel-hd"><span class="t">'+(m==='proc'?'Procedures':'Properties')+' &mdash; <span id="opCnt"></span></span>'
        +'<input class="search" id="opSearch" style="max-width:240px;margin:0" placeholder="Search..." value="'+esc(op.q)+'" autocomplete="off">'
        +'<button class="btn btn-ghost btn-sm" data-opact="all">All shown</button><button class="btn btn-ghost btn-sm" data-opact="none">None</button>'
        +'<button class="btn btn-ghost btn-sm" data-opact="reload">Reload</button></div><div class="op-grid" id="opList"></div></div>';
    }
    h+='<div class="actionbar"><button class="btn btn-exec btn-lg" id="opRun" data-opact="run">&#9654; Run</button>'
      +'<div class="grow"></div><span class="qcount" id="opProg"></span>'
      +'<button class="btn btn-ghost btn-lg hidden" id="opExp" data-opact="export">&#128190; Export Excel</button></div><div id="opRes"></div>';
    st.innerHTML=h; list(); results(); prog();
  }
  function list(){
    var el=$('opList'); if(!el) return;
    var h='',n=0;
    visible().forEach(function(i){
      n++;
      h+='<div class="op-row"><label><span class="op-no">'+n+'.</span><input type="checkbox" data-opi="'+esc(i.name)+'"'+(op.sel.has(i.name)?' checked':'')+'><b title="'+esc(i.info||'')+'">'+esc(i.name)+'</b></label>';
      if(i.params){
        var rq=[],nr=[];
        i.params.forEach(function(p){(p.required?rq:nr).push(p.name);});
        h+='<div class="op-par"><span class="op-k">Required:</span> '+(rq.length?esc(rq.join(', ')):'-')+'</div>'
          +'<div class="op-par"><span class="op-k">Not required:</span> '+(nr.length?esc(nr.join(', ')):'-')+'</div>';
      }
      h+='</div>';
    });
    el.innerHTML=h||'<div class="empty" style="padding:20px"><p>Nothing found.</p></div>';
    var c=$('opCnt'); if(c) c.textContent=op.sel.size+' of '+op.items.length+' selected';
  }
  function results(){
    var el=$('opRes'); if(!el) return;
    if(!op.results.length){el.innerHTML='';return;}
    var cnt={PASS:0,WARN:0,FAIL:0};
    op.results.forEach(function(r){cnt[r.status]=(cnt[r.status]||0)+1;});
    var h='<div style="margin-top:12px"><span class="op-st PASS">PASS</span> <b>'+cnt.PASS+'</b> &nbsp; <span class="op-st WARN">WARN</span> <b>'+cnt.WARN+'</b> &nbsp; <span class="op-st FAIL">FAIL</span> <b>'+cnt.FAIL+'</b></div>';
    h+='<div class="op-wrap"><table class="op-tbl"><thead><tr><th>Object</th><th>Test case</th><th>Query</th><th>Status</th><th>Result</th><th>Comments</th><th>API request</th></tr></thead><tbody>';
    op.results.forEach(function(r){
      h+='<tr><td>'+esc(r.object)+'</td><td>'+esc(r.testCase)+'</td><td>'+esc(r.query)+'</td><td><span class="op-st '+r.status+'">'+esc(r.status)+'</span></td><td>'+esc(r.result)+'</td><td>'+esc(r.comments)+'</td><td>'+esc(r.request)+'</td></tr>';
    });
    el.innerHTML=h+'</tbody></table></div>';
  }
  function prog(){
    var p=$('opProg'); if(p) p.textContent=op.running?('Running... '+op.results.length+' test(s)'):(op.job?'Done - '+op.results.length+' test(s)':'');
    var r=$('opRun'); if(r) r.disabled=op.running;
    var e=$('opExp'); if(e) e.classList.toggle('hidden',!op.job);
  }
  async function run(){
    var o={mode:op.mode};
    if(op.mode==='cud'){
      o.confirm=$('opConfirm').value.trim(); o.tag=$('opTag').value; o.seed=$('opSeed').value; o.cleanup=$('opClean').value; o.items=$('opItems').value;
      if(!o.confirm){alert('Type the TEST account name to confirm writes.');return;}
      if(!window.confirm('This will write to account: '+o.confirm+'. Continue?')) return;
    } else {
      if(!op.sel.size){alert('Select at least one item');return;}
      o.items=Array.from(op.sel).join(','); o.help=$('opHelp').value;
      if(op.mode==='proc'){ o.auth=$('opAuth').value; o.values=$('opVals').value; }
    }
    var r=await post('start',o);
    if(r.error){alert(r.error);return;}
    op.job=r.jobId; op.from=0; op.results=[]; op.running=true; results(); prog(); poll();
  }
  async function poll(){
    var r=await fetch('/api/ops/job?id='+op.job+'&from='+op.from); var j=await r.json();
    if(j.results){j.results.forEach(function(x){op.results.push(x);}); op.from=j.next;}
    op.running=(j.status==='running');
    if(j.status==='error') alert('Run failed: '+j.error);
    results(); prog();
    if(op.running) op.timer=setTimeout(poll,1500);
  }
  document.addEventListener('change',function(e){
    var t=e.target; if(!t||!t.dataset||t.dataset.opi===undefined) return;
    if(t.checked) op.sel.add(t.dataset.opi); else op.sel.delete(t.dataset.opi);
    var c=$('opCnt'); if(c) c.textContent=op.sel.size+' of '+op.items.length+' selected';
  });
  document.addEventListener('input',function(e){ if(e.target&&e.target.id==='opSearch'){op.q=e.target.value;list();} });
  document.addEventListener('click',function(e){
    var el=e.target.closest?e.target.closest('[data-opact]'):null; if(!el) return;
    var a=el.dataset.opact;
    if(a==='all') visible().forEach(function(i){op.sel.add(i.name);});
    else if(a==='none') op.sel.clear();
    else if(a==='reload'){loadList();return;}
    else if(a==='run'){run();return;}
    else if(a==='export'){ if(op.job) window.location.href='/api/ops/export?id='+op.job; return; }
    list();
  });
})();
</script>
""";
}
