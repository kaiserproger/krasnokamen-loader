import json
import math
from pathlib import Path
import sys
import tempfile
import time
from types import ModuleType, SimpleNamespace
import unittest
from unittest import mock

import battle_scenario
from battle_scenario import (
    approach_timeout, battle_model_errors, captured_shield_subject, complete_after_capture,
    live_player, pack_loaded_once_per_connection, prepare_combat_arena, require_fresh_screenshot,
    require_navigation_start, seed_report,
)


class CaptureLifecycleTest(unittest.TestCase):
    def test_missing_player_reports_the_lifecycle_and_capture(self):
        for state in ({}, {"in_play": False, "screen": {"title": "Disconnected"}},
                      {"in_play": True, "player": None}):
            with self.subTest(state=state):
                with self.assertRaisesRegex(RuntimeError, "shield-final-frame: client left Play or has no player"):
                    live_player(state, "shield-final-frame")
        player = {"x": 1, "y": 2, "z": 3}
        self.assertIs(live_player({"in_play": True, "player": player}, "camera"), player)

    def test_release_follows_successful_capture(self):
        with tempfile.TemporaryDirectory() as directory:
            battle = Path(directory)
            def capture():
                self.assertFalse((battle / "completion.done").exists())
                (battle / "shield.png").write_bytes(b"captured")
            complete_after_capture(battle, capture)
            self.assertTrue((battle / "shield.png").exists())
            self.assertTrue((battle / "completion.done").exists())

    def test_late_capture_waits_before_screenshot_and_release(self):
        with tempfile.TemporaryDirectory() as directory:
            battle = Path(directory)
            events = []
            def ready():
                self.assertFalse((battle / "completion.done").exists())
                events.append("ready")
            def capture():
                self.assertEqual(events, ["ready"])
                self.assertFalse((battle / "completion.done").exists())
                events.append("capture")
            complete_after_capture(battle, capture, ready)
            self.assertEqual(events, ["ready", "capture"])
            self.assertTrue((battle / "completion.done").exists())

    def test_failed_ready_never_captures_or_releases(self):
        with tempfile.TemporaryDirectory() as directory:
            battle = Path(directory)
            def ready():
                raise RuntimeError("server stopped before final capture")
            with self.assertRaisesRegex(RuntimeError, "server stopped"):
                complete_after_capture(battle, lambda: self.fail("captured before ready"), ready)
            self.assertFalse((battle / "completion.done").exists())

    def test_failed_capture_never_releases(self):
        with tempfile.TemporaryDirectory() as directory:
            battle = Path(directory)
            def capture():
                raise RuntimeError("client disconnected during screenshot")
            with self.assertRaisesRegex(RuntimeError, "disconnected"):
                complete_after_capture(battle, capture)
            self.assertFalse((battle / "completion.done").exists())

    def test_stale_guard_never_releases_late_capture_barrier(self):
        guard = {"entity_uuid": "guard", "alive": True, "raised_shield": True, "clear_view": True,
                 "screen_x": 0.1, "screen_y": -0.2, "screen_z": 0.9}
        for rows in (None, [], [guard | {"entity_uuid": "another-guard"}], [guard | {"alive": False}],
                     [guard | {"raised_shield": False}], [guard | {"clear_view": False}],
                     [guard | {"screen_x": 1.1}], [guard | {"screen_z": 1.1}]):
            with self.subTest(rows=rows), tempfile.TemporaryDirectory() as directory:
                battle = Path(directory)
                path = battle / "raised-shield-poses.png"
                if rows is not None:
                    path.with_name(path.name + ".gait.json").write_text(json.dumps(rows))
                with self.assertRaisesRegex(RuntimeError, "^raised_shield_in_frame:"):
                    complete_after_capture(battle, lambda: captured_shield_subject(path, "guard"))
                self.assertFalse((battle / "completion.done").exists())

    def test_existing_capture_output_never_releases_barrier(self):
        for suffix in (".png", ".png.gait.json"):
            with self.subTest(suffix=suffix), tempfile.TemporaryDirectory() as directory:
                battle = Path(directory)
                path = battle / "raised-shield-poses.png"
                (battle / ("raised-shield-poses" + suffix)).write_bytes(b"retained capture")
                with self.assertRaisesRegex(RuntimeError, "screenshot output already exists"):
                    complete_after_capture(battle, lambda: require_fresh_screenshot(path))
                self.assertFalse((battle / "completion.done").exists())

    def test_matching_live_raised_shield_releases_barrier(self):
        with tempfile.TemporaryDirectory() as directory:
            battle = Path(directory)
            path = battle / "raised-shield-poses.png"
            subject = {"entity_uuid": "guard", "alive": True, "raised_shield": True, "clear_view": True,
                       "screen_x": 0.1, "screen_y": -0.2, "screen_z": 0.9}
            witness = path.with_name(path.name + ".gait.json")
            complete_after_capture(battle, lambda: captured_shield_subject(path, "guard"),
                                   lambda: witness.write_text(json.dumps([subject])))
            self.assertTrue((battle / "completion.done").is_file())


class RunnerLifecycleTest(unittest.TestCase):
    def test_missing_recorder_exit_is_prompt_and_surfaced(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            repo = root / "repo"
            artifact = root / "artifact"
            pack_root = root / "pack"
            recorder = root / "no-such-recorder"
            (repo / "tools" / "battle").mkdir(parents=True)
            pack_root.mkdir()
            (repo / "tools" / "battle" / "run-battle.py").write_text(
                f"raise FileNotFoundError(2, 'No such file or directory', {str(recorder)!r})\n")

            runtime = ModuleType("tools.harness.runtime")
            class RunnerExited(RuntimeError):
                pass
            runtime.ChildExited = RunnerExited
            ports = iter((46101, 46102))
            runtime.reserve_port = lambda: next(ports)

            def wait_for_path_condition(path, timeout, condition, process=None):
                if process is None:
                    raise TimeoutError(f"filesystem event timeout for {path}")
                returncode = process.wait(timeout=1)
                raise RunnerExited(f"process exited with {returncode} while waiting on {path}")

            def stop_process(process, interrupt=False):
                if process is not None and process.poll() is None:
                    process.kill()
                    process.wait(timeout=1)

            runtime.wait_for_path_condition = wait_for_path_condition
            runtime.stop_process = stop_process
            tools = ModuleType("tools")
            tools.__path__ = []
            harness = ModuleType("tools.harness")
            harness.__path__ = []
            harness.runtime = runtime
            mcp = ModuleType("tools.harness.mcp")
            mcp.McpClient = object
            backends = ModuleType("tools.harness.backends")
            backends.__path__ = []
            light_wire = ModuleType("tools.harness.backends.light_wire")
            light_wire.LightWireProxy = light_wire.Reader = object
            modules = {
                "tools": tools,
                "tools.harness": harness,
                "tools.harness.runtime": runtime,
                "tools.harness.mcp": mcp,
                "tools.harness.backends": backends,
                "tools.harness.backends.light_wire": light_wire,
            }
            args = SimpleNamespace(
                repo_root=repo, artifact_dir=artifact, platform="neoforge", pin=root / "pin",
                recorder=recorder, recorder_data=root / "client-data", world=root / "world",
                pack_root=pack_root, hit_counter=root / "hits.py", seed=46, duration=150,
                late_capture=True, pack_preference="enabled")
            with mock.patch.dict(sys.modules, modules), mock.patch.object(sys, "path", sys.path.copy()):
                started = time.monotonic()
                returncode = battle_scenario.run(args)
                elapsed = time.monotonic() - started

            report = json.loads((artifact / "java-battle.json").read_text())
            self.assertEqual(returncode, 1)
            self.assertLess(elapsed, 5)
            self.assertIn("FileNotFoundError", report["error"])
            self.assertIn("no-such-recorder", report["error"])
            self.assertNotIn("filesystem event timeout", report["error"])


class BattlePackLoadTest(unittest.TestCase):
    def test_rejected_battle_model_and_metadata_fail(self):
        rejected = [
            '[Worker/ERROR] Failed to load model krasnokamen_battle:models/item/iron_lance.json',
            '[Worker/WARN] Missing block model: krasnokamen_battle:item/iron_halberd',
            '[Render thread/WARN] Error reading pack metadata, attempting fallback type',
        ]
        with tempfile.TemporaryDirectory() as root:
            log = Path(root) / 'client.log'
            log.write_text('\n'.join(rejected + [
                'Missing model for variant: Block{krasnokamen_loader:loader_block}',
                'Reloading ResourceManager: vanilla',
            ]))
            self.assertEqual(battle_model_errors([log]), {str(log): rejected})

    def test_valid_pack_load_has_no_errors(self):
        with tempfile.TemporaryDirectory() as root:
            log = Path(root) / 'client.log'
            log.write_text('Reloading ResourceManager: vanilla, server/123\n')
            self.assertEqual(battle_model_errors([log]), {str(log): []})


class PackLoadedOncePerConnectionTest(unittest.TestCase):
    @staticmethod
    def connection(connection, actor, actions=(3, 4, 0)):
        # Login is retained even if a connection never answers the pack.
        return [{"connection": connection, "actor": actor, "action": None}] + [
            {"connection": connection, "actor": actor, "action": action} for action in actions]

    def test_two_connections_one_success_each_pass(self):
        self.assertTrue(pack_loaded_once_per_connection(
            self.connection(11, "PovRed") + self.connection(12, "CamSpec")))

    def test_reconnects_must_all_load_once(self):
        self.assertTrue(pack_loaded_once_per_connection(
            self.connection(11, "PovRed") + self.connection(12, "CamSpec")
            + self.connection(13, "PovRed")))

    def test_successful_pair_does_not_hide_declined_third_connection(self):
        self.assertFalse(pack_loaded_once_per_connection(
            self.connection(11, "PovRed") + self.connection(12, "CamSpec")
            + self.connection(13, "PovRed", (1,))))

    def test_one_actor_cannot_answer_for_the_other(self):
        self.assertFalse(pack_loaded_once_per_connection(
            self.connection(11, "PovRed") + self.connection(12, "PovRed")))

    def test_missing_failed_duplicate_or_nonterminal_success_fails(self):
        for actions in ((), (3,), (1,), (2,), (5,), (6,), (7,),
                        (0, 0), (1, 0), (2, 0), (0, 3)):
            with self.subTest(actions=actions):
                self.assertFalse(pack_loaded_once_per_connection(
                    self.connection(11, "PovRed") + self.connection(12, "CamSpec", actions)))
        self.assertFalse(pack_loaded_once_per_connection(self.connection(11, "PovRed")))

    def test_unbound_or_changed_actor_fails(self):
        self.assertFalse(pack_loaded_once_per_connection([
            {"connection": 11, "action": 0}, {"connection": 12, "action": 0}]))
        rows = self.connection(11, "PovRed") + self.connection(12, "CamSpec")
        rows[-1]["actor"] = "PovRed"
        self.assertFalse(pack_loaded_once_per_connection(rows))

    def test_unrelated_actor_cannot_supply_missing_success(self):
        self.assertFalse(pack_loaded_once_per_connection(
            self.connection(11, "PovRed") + self.connection(12, "Other")))


class CombatArenaTest(unittest.TestCase):
    def test_flat_arena_preserves_a_real_six_block_approach(self):
        commands = []
        target = {"x": -10.2, "y": 80.9, "z": 20.7,
                  "entity_uuid": "12345678-1234-5678-1234-567812345678"}
        destination = prepare_combat_arena(commands.append, target)
        self.assertEqual(commands, [
            "fill -19 103 12 -3 107 28 minecraft:air",
            "fill -19 103 12 -3 103 28 minecraft:stone",
            "tp 12345678-1234-5678-1234-567812345678 -10.5 104 20.5",
            "tp PovRed -10.5 104 26.5 0 0",
        ])
        self.assertEqual(destination, (-10.5, 104, 26.5))
        self.assertEqual(math.dist(destination, (-10.5, 104, 20.5)), 6.0)

    def test_three_block_preimage_fails_the_navigation_setup(self):
        player = {"x": -10.5, "y": 104, "z": 23.5}
        target = {"x": -10.5, "y": 104, "z": 20.5}
        with self.assertRaisesRegex(RuntimeError, "navigation start must be > 4 blocks; observed 3.00"):
            require_navigation_start(player, target)

    def test_six_block_candidate_satisfies_the_navigation_setup(self):
        player = {"x": -10.5, "y": 104, "z": 26.5}
        target = {"x": -10.5, "y": 104, "z": 20.5}
        self.assertEqual(require_navigation_start(player, target), 6.0)


class ApproachTimeoutTest(unittest.TestCase):
    def test_timeout_never_outlives_the_combat_deadline(self):
        self.assertEqual(approach_timeout(90), 15)
        self.assertEqual(approach_timeout(4.7), 4)
        self.assertEqual(approach_timeout(0.2), 1)
        # Red before the fix: the loop passed a flat 15 and could wait 14 s past the deadline.
        self.assertLessEqual(approach_timeout(2), 2)


class SeedReportTest(unittest.TestCase):
    def test_receipt_names_the_seed_the_gate_ran(self):
        self.assertEqual(seed_report(42, 935), {"seed": 42, "world_seed": 935})
        # Red before the fix: java-battle.json carried no seed, so a red gate was not reproducible.
        self.assertIn("seed", seed_report(7, 935))


if __name__ == '__main__':
    unittest.main()
