"""시험용 화면을 만든다. 가짜 할 일 하나만 보인다."""
import sys
s = open(sys.argv[1], encoding="utf-8").read()
i = s.rindex("</body>")
open(sys.argv[2], "w", encoding="utf-8").write(s[:i] + '<script>addEventListener("load",()=>setTimeout(()=>{loadAll=async()=>{};document.getElementById("errbox").innerHTML="";document.getElementById("app").innerHTML=\'<section>\'+rowHtml({kind:"task",id:"x",title:"HANGULTEST",desc:""},\'<div class="dd">T</div>\',"",true,false)+\'</section>\';},2500))</script></body>' + s[i + 7:])
