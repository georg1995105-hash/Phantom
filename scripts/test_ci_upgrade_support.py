import os
import subprocess
import sys
import unittest
from unittest.mock import Mock

from ci_upgrade_support import GONE, UI_PATH, fresh_ui_xml, old_process_terminated, process_stat_command, wait_for_verified_main_exit


PID, START = 42, 123456
PACKAGE = "xyz.wraithnet.phantom"


def stat(state="S", pid=PID, start=START):
    return f"{pid} (name with ) spaces) " + " ".join([state] + ["0"] * 18 + [str(start)] + ["0"] * 30)


class ServerRttTest(unittest.TestCase):
    def test_api37_sibling_and_nested_rtts_do_not_cross_rows(self):
        from xml.etree.ElementTree import fromstring
        from ci_upgrade_support import compact_server_rtts
        xml = ('<hierarchy><node bounds="[61,1156][901,1282]">'
               '<node bounds="[61,1156][901,1282]" content-desc="Выбрать сервер QuicProbe"/>'
               '<node text="145 мс"/></node>'
               '<node content-desc="Выбрать сервер BareTcp"><node text="81 мс"/></node>'
               '<node text="56 мс"/></hierarchy>')
        self.assertEqual(compact_server_rtts(fromstring(xml)),
                         {"QuicProbe": "145 мс", "BareTcp": "81 мс"})
        for bad in ("—", "0 мс", "TCP · 145 мс"):
            self.assertEqual(compact_server_rtts(fromstring(xml.replace("145 мс", bad))),
                             {"BareTcp": "81 мс"})


class ProcessExitTest(unittest.TestCase):
    def test_verified_absent_pid_and_zombie(self):
        self.assertTrue(old_process_terminated(GONE, PID, START))
        self.assertTrue(old_process_terminated(stat("Z"), PID, START))
        self.assertFalse(old_process_terminated(stat(), PID, START))

    def test_reused_pid_even_if_zombie(self):
        for value in (stat("S", start=START + 1), stat("Z", start=START + 1), stat("Z", pid=PID + 1)):
            with self.subTest(value=value), self.assertRaises(AssertionError):
                old_process_terminated(value, PID, START)

    def test_empty_and_malformed_output_never_prove_death(self):
        for value in ("", "unreadable", "42 (p) Z", GONE + "\nerror", stat("?")):
            with self.subTest(value=value), self.assertRaises(AssertionError):
                old_process_terminated(value, PID, START)

    def test_shell_read_race_and_error(self):
        # These local Linux subprocesses exercise the shell protocol only, not Android.
        # Simulate the already-verified emulator/root identity and an unsuccessful read.
        prefix = "getprop() { echo 1; }; id() { echo 0; }; cat() { return 1; }; "
        child = subprocess.Popen([sys.executable, "-c", "pass"])
        child.wait(timeout=5)
        self.assertFalse(os.path.exists(f"/proc/{child.pid}"))
        gone = subprocess.run(["sh", "-c", prefix + process_stat_command(child.pid)], capture_output=True, text=True)
        self.assertEqual(gone.returncode, 0)
        self.assertEqual(gone.stdout.strip(), GONE)
        live = subprocess.run(["sh", "-c", prefix + process_stat_command(os.getpid())], capture_output=True, text=True)
        self.assertEqual(live.returncode, 98)
        self.assertNotIn(GONE, live.stdout)

    def test_shell_requires_root_and_emulator(self):
        for prefix in ("getprop() { echo 0; }; id() { echo 0; }; ",
                       "getprop() { echo 1; }; id() { echo 2000; }; "):
            result = subprocess.run(["sh", "-c", prefix + process_stat_command(os.getpid())], capture_output=True, text=True)
            self.assertEqual(result.returncode, 97)
            self.assertNotIn(GONE, result.stdout)

    def test_wait_keeps_same_budget(self):
        check = Mock(side_effect=[stat(), stat(), GONE])
        sleep = Mock()
        wait_for_verified_main_exit(PID, START, check, sleep)
        self.assertEqual(check.call_count, 3)
        self.assertEqual(sleep.call_count, 2)
        check = Mock(return_value=stat())
        with self.assertRaises(AssertionError):
            wait_for_verified_main_exit(PID, START, check, Mock())
        self.assertEqual(check.call_count, 25)

    def test_adb_error_is_not_death(self):
        for error in (subprocess.CalledProcessError(98, "adb"), subprocess.TimeoutExpired("adb", 8)):
            with self.subTest(error=error), self.assertRaises(type(error)):
                wait_for_verified_main_exit(PID, START, Mock(side_effect=error), Mock())


class FreshUiTest(unittest.TestCase):
    def test_removes_old_xml_before_read(self):
        check = Mock(side_effect=["", "UI hierarchy dumped", "<hierarchy/>"])
        self.assertEqual(fresh_ui_xml(PACKAGE, check_output=check), "<hierarchy/>")
        self.assertEqual([call.args[0] for call in check.call_args_list], [
            ["adb", "shell", "rm", "-f", UI_PATH],
            ["adb", "shell", "uiautomator", "dump", UI_PATH],
            ["adb", "shell", "cat", UI_PATH]])

    def test_missing_consumes_existing_attempt_only(self):
        missing = subprocess.CalledProcessError(1, "cat", output="No such file or directory")
        check = Mock(side_effect=["", "null root", missing, "", ""])
        self.assertIsNone(fresh_ui_xml(PACKAGE, True, check))
        self.assertEqual(check.call_count, 5)
        with self.assertRaises(subprocess.CalledProcessError):
            fresh_ui_xml(PACKAGE, False, Mock(side_effect=["", "null root", missing]))

    def test_crash_anr_and_other_errors_remain_fatal(self):
        missing = subprocess.CalledProcessError(1, "cat", output="No such file or directory")
        for evidence in ([PACKAGE], ["", PACKAGE]):
            with self.assertRaises(AssertionError):
                fresh_ui_xml(PACKAGE, True, Mock(side_effect=["", "null root", missing, *evidence]))
        denied = subprocess.CalledProcessError(1, "cat", output="Permission denied")
        with self.assertRaises(subprocess.CalledProcessError):
            fresh_ui_xml(PACKAGE, True, Mock(side_effect=["", "null root", denied]))
        with self.assertRaises(AssertionError):
            fresh_ui_xml(PACKAGE, True, Mock(side_effect=["", "dump", ""]))


if __name__ == "__main__":
    unittest.main()
