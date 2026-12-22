from pathlib import Path
p=Path('product/app/src/main/java/xyz/wraithnet/phantom/service/VpnSettingsProvider.kt')
s=p.read_text()
needle='        if (method == "persisted" || method == "resume") {'
assert s.count(needle)==1 and 'qa_once_076_resume' not in s
s=s.replace(needle,needle+'''
            // Only in the throw-away test binary. Source tag and stable channel are never changed.
            if (method == "resume" && java.io.File(context.filesDir, "qa_once_076_resume").delete()) {
                check(java.io.File(context.filesDir, "qa_seen_076_resume").createNewFile())
                throw IllegalStateException("QA: one temporary provider-read failure")
            }''',1)
p.write_text(s)
