"""随机中断调度及原 Run 的进展判定。"""
import signal
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from eval.engine.files import read_json
from eval.experiments import recovery


class RecoveryTest(unittest.TestCase):
    active = dict(status="RUNNING", replies=1, results=0, unknowns=0, attempts=1, active=1)

    def test_schedule_is_repeatable_and_bounded(self):
        draws = recovery.schedule(19, 4, .3, .8)
        self.assertEqual(draws, recovery.schedule(19, 4, .3, .8))
        self.assertEqual(len(set(draws)), 4)
        self.assertTrue(all(.3 <= delay <= .8 for delay in draws))
        for args in [(0, 1, 2), (1, 0, 2), (1, 2, 1), (1, 1, float("inf")), (1, float("nan"), 1)]:
            with self.assertRaises(ValueError):
                recovery.schedule(19, *args)

    def test_stop_before_draw_does_not_count_as_injected_failure(self):
        process = Mock()
        process.wait.return_value = 0
        with self.assertRaises(recovery.service.ServiceExited):
            recovery.interrupt(process, .5, None, {}, 0, [])
        process.kill.assert_not_called()

    def test_must_confirm_in_flight_attempt_and_signal_exit(self):
        process = Mock()
        process.wait.side_effect = [subprocess.TimeoutExpired("java", .5)]
        with patch.object(recovery, "progress", return_value=dict(self.active, status="COMPLETED")):
            with self.assertRaises(RuntimeError):
                recovery.interrupt(process, .5, None, {}, 0, [])
        process.kill.assert_not_called()
        for code in [0, -signal.SIGTERM]:
            process.wait.side_effect = [subprocess.TimeoutExpired("java", .5), code]
            with patch.object(recovery, "progress", return_value=self.active):
                with self.assertRaisesRegex(RuntimeError, "SIGKILL"):
                    recovery.interrupt(process, .5, None, {}, 0, [])

    def test_completion_needs_new_reply_and_unknown_outcome_without_replay(self):
        state = dict(status="COMPLETED", replies=2, results=1, unknowns=1, attempts=1, active=0)
        recovery.check_step(state, 1, True)
        for change in [dict(status="ABORTED"), dict(replies=1), dict(unknowns=0), dict(attempts=2), dict(active=1)]:
            with self.assertRaises(RuntimeError):
                recovery.check_step({**state, **change}, 1, True)

    def test_failure_receipt_survives_and_cannot_be_overwritten(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / "run"
            with patch.object(recovery.service, "build_service", side_effect=RuntimeError("build")):
                with self.assertRaisesRegex(RuntimeError, "build"):
                    recovery.exercise(output, 3, 1, .5, 1)
            report = read_json(output / "result.json")
            self.assertEqual(report["status"], "FAILED")
            with self.assertRaises(FileExistsError):
                recovery.exercise(output, 9, 1, .5, 1)
            self.assertEqual(report, read_json(output / "result.json"))
