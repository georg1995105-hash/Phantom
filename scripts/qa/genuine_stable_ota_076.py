"""Real published update acceptance on a fresh disposable Android 13 AVD."""
import os,re,shlex,subprocess,time,xml.etree.ElementTree as ET
P="xyz.wraithnet.phantom"
MARK="PhantomOTAKeep076"
OLD="140a2e80876c9ab462c76cad95ef528ab5c54ac44e5618a1fcf2d9d7670d277d"
NEW="da87dcc7ae2bddde643cf8bf81e7bd2a9d99713d407e84aab23e42a1d101a965"
def adb(*v):return subprocess.check_output(["adb",*v],text=True,stderr=subprocess.PIPE,timeout=35).strip()
def sh(*v):return adb("shell",*v)
def state():
 s=sh("dumpsys","package",P)
 def val(rx):return re.search(rx,s,re.M)[1].strip()
 path=sh("pm","path",P).splitlines()[0].removeprefix("package:")
 assert path.startswith("/data/app/") and path.endswith("/base.apk")
 uid=re.search(r"^package:"+re.escape(P)+r" uid:(\d+)$",sh("pm","list","packages","-U",P),re.M)[1]
 return val(r"^\s*versionName=(\S+)"),int(val(r"^\s*versionCode=(\d+)")),uid,val(r"^\s*firstInstallTime=(.+)$"),sh("sha256sum",path).split()[0]
def nodes():
 try:
  sh("uiautomator","dump","/sdcard/ota-076-view.xml")
  return [n.attrib for n in ET.fromstring(adb("exec-out","cat","/sdcard/ota-076-view.xml")).iter("node")]
 except (ET.ParseError,subprocess.SubprocessError):return []
def labels(n):return [n.get(k,"").strip() for k in ("text","content-desc")]
def find(ns,*ss):return next((n for n in ns if any(v.casefold()==s.casefold() for v in labels(n) for s in ss)),None)
def tap(n):
 p=list(map(int,re.findall(r"-?\d+",n["bounds"])));assert len(p)==4 and p[0]<p[2] and p[1]<p[3]
 sh("input","tap",str((p[0]+p[2])//2),str((p[1]+p[3])//2));time.sleep(.45)
def scroll():
 w,h=map(int,re.search(r"(\d+)x(\d+)",sh("wm","size")).groups())
 sh("input","swipe",str(w//2),str(int(h*.76)),str(w//2),str(int(h*.32)),"430");time.sleep(.45)
def target(*ss,timeout=35,move=False,click=True):
 end=time.monotonic()+timeout;nsc=0
 while time.monotonic()<end:
  ns=nodes();n=find(ns,*ss)
  if n:
   if click:tap(n)
   return n
  if move and nsc%2:scroll()
  nsc+=1;time.sleep(.5)
 raise RuntimeError("UI control not found: "+"/".join(ss))
def marker(ns):return any(MARK in v for n in ns for v in labels(n))
def profile():
 end=time.monotonic()+25
 while time.monotonic()<end:
  ns=nodes()
  maybe=find(ns,"Позже","Не сейчас","Later","Not now")
  if maybe and find(ns,"Версия 0.3.76","Обновление Phantom"):tap(maybe);continue
  if marker(ns):return True
  n=next((x for x in ns if any(v.startswith("Раскрыть подписку ") for v in labels(x))),None)
  if n:tap(n)
  else:scroll()
 return False
def launch():sh("am","start","-a","android.intent.action.MAIN","-c","android.intent.category.LAUNCHER","-n",P+"/.MainActivity")
def installer(ns):
 pkgs={n.get("package","") for n in ns};words=[v.casefold() for n in ns for v in labels(n)]
 assert not any(b in v for v in words for b in ("blocked by play protect","harmful app","dangerous app","вредоносное приложение","игнорировать риски")),"System security warning; not overridden"
 if pkgs & {"com.android.chrome","org.mozilla.firefox","com.google.android.apps.chrome"}:raise RuntimeError("Unexpected external browser instead of in-app updater")
 if P in pkgs and any("0.3.76" in s for s in words):
  n=find(ns,"Установить обновление","Установить")
  if n and n.get("enabled")=="true":tap(n);return
 if pkgs & {"com.android.packageinstaller","com.google.android.packageinstaller","com.android.permissioncontroller","com.google.android.permissioncontroller"}:
  n=find(ns,"Update","Обновить","Install","Установить")
  if n and n.get("enabled")=="true":tap(n);return
  n=find(ns,"Settings","Настройки")
  if n and any("unknown" in v or "неизвестн" in v for v in words):tap(n);return
 if "com.android.settings" in pkgs and find(ns,"Allow from this source","Разрешить установку из этого источника","Разрешить из этого источника"):
  n=next((n for n in ns if n.get("checkable")=="true"),None)
  if n and n.get("checked")=="false":tap(n)
  sh("input","keyevent","KEYCODE_BACK")
def main():
 # Only install the already-public old baseline by adb; never adb-install the target.
 adb("install","previous-075.apk");old=state();assert old[:2]==("0.3.75",102) and old[-1]==OLD
 launch();time.sleep(3)
 n=find(nodes(),"Позже","Не сейчас","Later","Not now")
 if n:tap(n)
 uri="vless://11d2eeb4-d51b-4aba-be11-deedede07600@192.0.2.1:443?encryption=none&security=tls&type=tcp&sni=example.invalid#"+MARK
 sh("am","start","-a","android.intent.action.VIEW","-d",shlex.quote(uri),"-n",P+"/.MainActivity")
 end=time.monotonic()+45
 while time.monotonic()<end:
  ns=nodes()
  if marker(ns) and find(ns,"Вкладка Главная"):break
  n=find(ns,"Импортировать","Сохранить","Добавить","Позже","Не сейчас")
  if n:tap(n)
  elif marker(ns):break
  time.sleep(.6)
 else:raise RuntimeError("Synthetic profile not visible before update")
 sh("am","force-stop",P);launch();time.sleep(2);assert profile(),"Profile did not persist before update"
 target("Вкладка Настройки");target("Тема оформления",move=True);target("Светлая",move=True);sh("input","keyevent","KEYCODE_BACK");target("Светлая",click=False)
 target("О приложении",move=True);target("Проверить обновление приложения","Проверить обновления",move=True)
 target("Версия 0.3.76","Доступна версия 0.3.76",timeout=75,click=False);target("Обновить")
 end=time.monotonic()+360
 while time.monotonic()<end:
  if re.search(r"^\s*versionName=0\.3\.76\s*$",sh("dumpsys","package",P),re.M):break
  installer(nodes());time.sleep(1.5)
 else:raise RuntimeError("Published candidate was not installed through the real updater")
 new=state();assert new[:2]==("0.3.76",103) and new[2:4]==old[2:4] and new[-1]==NEW
 sh("am","force-stop",P);launch();time.sleep(2)
 home=find(nodes(),"Вкладка Главная")
 if home:tap(home)
 assert profile(),"Synthetic profile lost after update";target("Вкладка Настройки");target("Светлая",move=True,click=False)
 print("GENUINE_STABLE_OTA_PASS baseline=0.3.75/102 target=0.3.76/103 same_UID=true same_firstInstallTime=true profile_and_theme_retained=true installed_sha256="+new[-1])
if __name__=="__main__":
 try:main()
 except Exception:
  try:
   prefix=("Обнов","Провер","Настрой","Добав","Импорт","Скач","Установ","Вкладка ","О приложении","Ошибка","Версия ","GitHub временно","Сервис обнов","Update","Install","Settings","Allow ","Not now","Cancel","Next","Отмена")
   print("VISIBLE_GENERIC_CONTROLS",sorted({v[:70] for n in nodes() for v in labels(n) if v.startswith(prefix) and not any(ch in v for ch in ("/","@","?","="))})[:24])
  except Exception:pass
  raise
