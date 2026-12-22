from pathlib import Path
src=Path('product/app/src/main/java/xyz/wraithnet/phantom/service')
def exact(p,old,new):
 s=p.read_text();assert s.count(old)==1,('QA integration seam missing',p.name,old);p.write_text(s.replace(old,new,1))
p=src/'VpnSettingsProvider.kt'
needle='        if (method == "persisted" || method == "resume") {'
exact(p,needle,needle+'''
            if (method == "resume") for (scenario in listOf("auto", "stop", "revoke")) {
                if (!java.io.File(context.filesDir, "qa_arm_076_" + scenario).delete()) continue
                check(java.io.File(context.filesDir, "qa_seen_076_" + scenario).createNewFile())
                if (scenario != "auto") {
                    java.io.File(context.filesDir, "qa_expect_076_" + scenario).createNewFile()
                    val r = context.contentResolver.call(android.net.Uri.parse(
                        "content://" + context.packageName + ".vpn-runtime"),
                        "qa_private_lifetime_event", scenario, null)
                    check(r?.getBoolean("queued") == true)
                }
                throw IllegalStateException("QA: one temporary provider-read failure")
            }''')
p=src/'VpnRuntimeProvider.kt'
needle='override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = when (method) {'
exact(p,needle,needle+'''
        "qa_private_lifetime_event" -> android.os.Bundle().apply {
            putBoolean("queued", PhantomVpnService.qaOnlyDeliverEvent(arg))
        }''')
p=src/'PhantomVpnService.kt'
needle='        @Volatile private var liveService: PhantomVpnService? = null'
exact(p,needle,needle+'''

        internal fun qaOnlyDeliverEvent(kind: String?): Boolean {
            val svc = liveService ?: return false
            return when (kind) {
                "stop" -> svc.startService(android.content.Intent(svc, PhantomVpnService::class.java)
                    .setAction(ACTION_STOP)) != null
                "revoke" -> android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (liveService === svc) svc.onRevoke()
                }
                else -> false
            }
        }''')
needle='            ACTION_STOP -> {\n'
exact(p,needle,needle+'''                if (java.io.File(filesDir, "qa_expect_076_stop").delete())
                    java.io.File(filesDir, "qa_handled_076_stop").createNewFile()
''')
needle='    override fun onRevoke() {\n'
exact(p,needle,needle+'''        if (java.io.File(filesDir, "qa_expect_076_revoke").delete())
            java.io.File(filesDir, "qa_handled_076_revoke").createNewFile()
''')
