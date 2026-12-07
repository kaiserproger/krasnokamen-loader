#!/usr/bin/env python3
"""MC 26.1.2 Loader battle gate over the core harness lifecycle (private Xvfb)."""
from __future__ import annotations

import argparse
import functools
import hashlib
import http.server
import json
import math
from pathlib import Path
import secrets
import struct
import subprocess
import sys
import threading
import time
import zipfile


def pack_loaded_once_per_connection(rows: list[dict]) -> bool:
    """Both actors loaded once on every login, including reconnects.

    Rows include a login marker (action=None), so an unanswered connection
    cannot disappear. Status order is wire order, not a count of successes.
    """
    connections = {}
    for row in rows:
        connection, actor = row.get("connection"), row.get("actor")
        if connection is None or actor not in ("PovRed", "CamSpec"):
            return False
        owner, actions = connections.setdefault(connection, (actor, []))
        if owner != actor:
            return False
        action = row.get("action")
        if action is not None:
            actions.append(action)
    return (
        {actor for actor, _ in connections.values()} == {"PovRed", "CamSpec"}
        and all(actions and actions[-1] == 0 and actions.count(0) == 1
                and all(action in (0, 3, 4) for action in actions)
                for _, actions in connections.values())
    )


def seed_report(seed, world_seed):
    """The seeds a gate run used, recorded in its receipt: a red gate must be reproducible from it."""
    return {"seed": seed, "world_seed": world_seed}


APPROACH_TIMEOUT_SECONDS = 15


def approach_timeout(seconds_left: float) -> int:
    """Per-approach MCP timeout, never longer than the combat deadline that is left.

    A flat 15 s call issued just before the deadline reports a missed blue target on a fight that
    was still walking; the receipt then cannot tell a stuck battle from an exhausted budget."""
    return max(1, min(APPROACH_TIMEOUT_SECONDS, int(seconds_left)))


def prepare_combat_arena(console, target):
    """Give the late-camera approach flat terrain without removing out-of-reach navigation."""
    x, y, z = (math.floor(target[axis]) for axis in ("x", "y", "z"))
    y += 24
    console(f"fill {x - 8} {y - 1} {z - 8} {x + 8} {y + 3} {z + 8} minecraft:air")
    console(f"fill {x - 8} {y - 1} {z - 8} {x + 8} {y - 1} {z + 8} minecraft:stone")
    console(f"tp {target['entity_uuid']} {x + 0.5} {y} {z + 0.5}")
    destination = (x + 0.5, y, z + 6.5)
    console(f"tp PovRed {destination[0]} {destination[1]} {destination[2]} 0 0")
    return destination


def require_navigation_start(player, target):
    """Fail the late-camera setup unless real out-of-reach navigation is required."""
    distance = math.dist([player[axis] for axis in ("x", "y", "z")],
                         [target[axis] for axis in ("x", "y", "z")])
    if distance <= 4.0:
        raise RuntimeError("java-battle-end-camera setup failed: navigation start must be > 4 blocks; "
                           f"observed {distance:.2f}")
    return distance


def live_player(state, label):
    """A lost client is a lifecycle failure, not an absent dictionary key."""
    player = state.get("player")
    if not state.get("in_play") or not isinstance(player, dict):
        raise RuntimeError(f"{label}: client left Play or has no player; screen={state.get('screen')}")
    return player


def complete_after_capture(battle, capture, wait_ready=None):
    """Never release the server's completion barrier on a failed capture."""
    if wait_ready is not None:
        wait_ready()
    capture()
    (battle / "completion.done").touch(exist_ok=False)


def captured_shield_subject(path, guard_uuid):
    """Verify the selected guard against the render inputs captured with the PNG."""
    frame_path = path.with_name(path.name + ".gait.json")
    if not frame_path.is_file():
        raise RuntimeError(f"raised_shield_in_frame: no same-frame witness for {path}")
    rendered = json.loads(frame_path.read_text())
    subject = next((row for row in rendered if row.get("entity_uuid") == guard_uuid), {})
    if not (subject.get("alive") is True
            and subject.get("raised_shield") is True
            and subject.get("clear_view") is True
            and all(-1 < subject.get(axis, math.nan) < 1 for axis in ("screen_x", "screen_y", "screen_z"))):
        raise RuntimeError(f"raised_shield_in_frame: selected guard {guard_uuid} "
                           f"is not live, clear and blocking in {path}: {subject}")
    return subject


def battle_model_errors(paths):
    """Fail the functional gate on rejected battle models or pack metadata."""
    return {str(path): [line for line in path.read_text(errors="replace").splitlines()
                       if "Error reading pack metadata" in line or
                       ("krasnokamen_battle:" in line and
                        ("Failed to load model" in line or "Missing block model:" in line))]
            for path in paths}


def require_fresh_screenshot(path):
    if path.exists() or path.with_name(path.name + ".gait.json").exists():
        raise RuntimeError(f"screenshot output already exists: {path}")


def save_enabled_server(game: Path, address: str) -> None:
    """Vanilla per-server Resource Packs=Enabled; never stages a resource-pack folder."""
    def utf(value):
        encoded = value.encode("utf-8")
        return struct.pack(">H", len(encoded)) + encoded
    entry = (b"\x08" + utf("name") + utf("Java battle gate")
             + b"\x08" + utf("ip") + utf(address)
             + b"\x01" + utf("acceptTextures") + b"\x01\x00")
    (game / "servers.dat").write_bytes(b"\x0a\x00\x00\x09" + utf("servers")
                                      + b"\x0a\x00\x00\x00\x01" + entry + b"\x00")


def run(args):
    repo, artifact = args.repo_root.resolve(), args.artifact_dir.resolve()
    artifact.mkdir(parents=True, exist_ok=True)
    sys.path.insert(0, str(repo))
    from tools.harness import runtime
    from tools.harness.mcp import McpClient
    from tools.harness.backends.light_wire import LightWireProxy, Reader

    report = {"functional_passed": False, "minecraft": "26.1.2", "platform": args.platform,
              # The seed the gate actually ran, so a red gate is reproducible from its own receipt.
              **seed_report(args.seed, 935),
              "agent_run": True, "count_per_side": 1500, "checks": {}, "screenshots": [],
              "commands": [], "observations": {},
              "visual_review": {"status": "pending", "required": [
                  "3D weapons", "3D shields", "horse and rider", "raised shield pose"]}}
    clients, server, xvfb, httpd, proxy = [], None, None, None, None
    logs = []
    battle = artifact / "battle"

    def record(name, value):
        report["observations"][name] = value
        (artifact / "java-battle.json").write_text(json.dumps(report, indent=2) + "\n")
        return value

    def check(condition, message):
        if not condition:
            raise RuntimeError(message)

    def shot(client, name, wait_overlay=True):
        if wait_overlay:
            state_until(client, lambda s: not s.get("overlay", {}).get("open"), name + "-capture-ready")
        path = artifact / "screenshots" / (name + ".png")
        require_fresh_screenshot(path)
        result = client.call_tool("minecraft_screenshot", {"path": str(path)})
        check(path.is_file() and path.stat().st_size > 1024, f"screenshot missing: {result}")
        report["screenshots"].append(str(path))
        return path

    def state_until(client, predicate, label, seconds=120):
        state = runtime.current_client_state(client, seconds)
        deadline = time.monotonic() + seconds
        while not predicate(state):
            state = runtime.next_client_state(client, state, deadline)
        return record(label, state)

    def server_line(phrase):
        path = battle / "server.log"
        def condition():
            if server.poll() is not None:
                raise RuntimeError(f"battle runner exited {server.returncode}; see battle-runner.log")
            text = path.read_text(errors="replace") if path.exists() else ""
            matches = [line for line in text.splitlines() if phrase in line]
            return bool(matches), matches[-1] if matches else None
        return runtime.wait_for_path_condition(path, 240, condition, process=server)

    def console(command):
        report.setdefault("console", []).append(command)
        with (battle / "console.fifo").open("w") as sink:
            sink.write(command + "\n")

    def kit(client):
        return [client.call_tool("minecraft_read_item_components", {"source": "player", "slot": slot})
                for slot in range(41)]

    def kit_identity(stacks):
        # Ordinary wear is not a kit change; all identities, models, dyes and custody still match.
        return [{**stack, "components": {key: value for key, value in stack.get("components", {}).items()
                                        if key != "minecraft:damage"}} for stack in stacks]

    def face_target(client, target, label, height):
        # Recenter after chunk/renderer settling: cavalry may have moved meanwhile.
        camera = live_player(runtime.current_client_state(client, 30), label)
        dx, dz = target["x"] - camera["x"], target["z"] - camera["z"]
        yaw = math.degrees(math.atan2(-dx, dz))
        pitch = math.degrees(math.atan2(camera["y"] + 1.62 - target["y"] - height, math.hypot(dx, dz)))
        console(f'tp CamSpec {camera["x"]} {camera["y"]} {camera["z"]} {yaw} {pitch}')
        state_until(client, lambda s: abs((live_player(s, label)["yaw"] - yaw + 180) % 360 - 180) < 1
                    and abs(live_player(s, label)["pitch"] - pitch) < 1, label)
        client.call_tool("minecraft_wait_ticks", {"ticks": 2})

    try:
        pack = artifact / "battle.zip"
        with zipfile.ZipFile(pack, "w", zipfile.ZIP_DEFLATED) as archive:
            for path in sorted(args.pack_root.rglob("*")):
                if path.is_file():
                    archive.write(path, path.relative_to(args.pack_root))
        sha1 = hashlib.sha1(pack.read_bytes()).hexdigest()
        handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(artifact))
        httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
        threading.Thread(target=httpd.serve_forever, daemon=True).start()
        url = f"http://127.0.0.1:{httpd.server_port}/battle.zip"
        report["resource_pack"] = {"url": url, "sha1": sha1, "source": str(args.pack_root),
                                   "required": False, "client_preference": args.pack_preference,
                                   "policy": "vanilla server push, clean client, no local resourcepacks"}
        port, dashboard = runtime.reserve_port(), runtime.reserve_port()
        command = [sys.executable, str(repo / "tools/battle/run-battle.py"), "--take",
                   "--pin", str(args.pin), "--client", str(args.recorder), "--client-data", str(args.recorder_data),
                   "--cache", str(repo / "data/vanilla"), "--world", str(args.world), "--world-seed", "935",
                   "--seed", str(args.seed), "--scenario", "field-10k", "--count", "1500",
                   "--view-distance", "18", "--run-dir", str(battle), "--duration", str(args.duration),
                   "--port", str(port), "--dashboard-port", str(dashboard), "--console-fifo",
                   "--completion-timeout", "240",
                   "--live-player", "PovRed:red", "--live-spectator", "CamSpec", "--live-timeout", "3600",
                   "--resource-pack-url", url, "--resource-pack-sha1", sha1]
        report["commands"].append(command)
        log = (artifact / "battle-runner.log").open("wb")
        logs.append(log)
        server = subprocess.Popen(command, cwd=repo, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        runtime.wait_for_path_condition(battle, 240, lambda: (battle.is_dir(), None), process=server)
        server_line("Krasnokamen is listening")
        xvfb, display, log = runtime.start_xvfb(artifact)
        logs.append(log)
        pack_statuses = []
        handshakes, actors = set(), {}
        def client_packet(wire, phase, packet, payload):
            connection = id(wire)
            if phase == "login" and packet == 0:
                if connection not in handshakes:
                    handshakes.add(connection)
                    return
                reader = Reader(payload)
                actor = reader.take(reader.varint()).decode("utf-8")
                actors[connection] = actor
                pack_statuses.append({"connection": connection, "actor": actor, "action": None})
            if phase == "configuration" and packet == 6:
                pack_statuses.append({"connection": connection, "actor": actors.get(connection),
                                      "pack_id": payload[:16].hex(),
                                      "action": Reader(payload, 16).varint()})
        proxy = LightWireProxy(port, artifact, client_packet_observer=client_packet, decode_light=False)
        for name in ("PovRed", "CamSpec"):
            game = artifact / name / "game"
            game.mkdir(parents=True)
            if args.pack_preference == "enabled":
                save_enabled_server(game, proxy.address)
            (game / "options.txt").write_text("version:4790\nonboardAccessibility:false\nguiScale:2\nrenderDistance:10\nsimulationDistance:5\nmaxFps:30\npauseOnLostFocus:false\nfullscreen:false\ntutorialStep:none\n")
            token, mcp_port = secrets.token_urlsafe(32), runtime.reserve_port()
            process, log = runtime.start_client(game_dir=game, log_path=artifact / f"{name}.log", token=token,
                mcp_port=mcp_port, username=name, display=display, platform=args.platform, client_profile="loader")
            clients.append((process, None))
            logs.append(log)
            report["commands"].append(process.args)
            client = McpClient(f"http://127.0.0.1:{mcp_port}/mcp", token, 180)
            clients[-1] = (process, client)
            client.initialize()
            runtime.wait_client_ready_for_connect(client, 120)
            client.call_tool("minecraft_connect", {"server_addr": proxy.address})
            state = runtime.current_client_state(client, 120)
            deadline = time.monotonic() + 120
            saw_pack_prompt = False
            while not state.get("in_play"):
                screen = state.get("screen", {})
                if screen.get("title") in {
                        f"Allow Krasnokamen content from {host}:{proxy.address.rsplit(':', 1)[1]}?"
                        for host in ("127.0.0.1", "localhost")}:
                    shot(client, name + "-loader-permission")
                    record(name + "-loader-permission", state)
                    client.call_tool("minecraft_click_confirmation_button",
                                     {"expected_title": screen["title"], "button_label": "Allow"})
                    state = runtime.next_client_state(client, state, deadline)
                    continue
                if screen.get("class", "").endswith("ConfirmScreen"):
                    record(name + "-first-connection-prompt", state)
                    shot(client, name + "-resource-pack-prompt", wait_overlay=False)
                    if args.pack_preference == "prompt" and screen.get("title") == (
                            "This server recommends the use of a custom resource pack."):
                        saw_pack_prompt = True
                        client.call_tool("minecraft_click_confirmation_button",
                                         {"expected_title": screen["title"], "button_label": "No"})
                        state = runtime.next_client_state(client, state, deadline)
                        continue
                    raise RuntimeError(f"{name}: automatic pack acceptance stopped at {screen}")
                if screen.get("class", "").endswith("DisconnectedScreen"):
                    shot(client, name + "-disconnected")
                    raise RuntimeError(f"{name}: disconnected: {screen}")
                state = runtime.next_client_state(client, state, deadline)
            state_until(client, lambda s: s.get("in_play") and not s.get("overlay", {}).get("open"), name + "-joined")
            shot(client, name + "-joined")
            if args.pack_preference == "prompt":
                check(saw_pack_prompt, "default server preference did not show its optional-pack prompt")
                record("pack-statuses", pack_statuses)
                declined = any(row["action"] == 1 for row in pack_statuses)
                check(declined, "No did not send a Declined resource-pack response")
                report["case"] = "default-pack-policy-only"
                report["checks"] = {"default_prompt_observed": True, "optional_decline_stays_connected": True}
                report["visual_review"]["status"] = "not-applicable"
                report["functional_passed"] = True
                return 0
        pov, cam = [client for _, client in clients]
        server_line("Battle started tick=")
        placed = server_line("Battle live placed: PovRed")
        record("placed", placed)
        before = record("kit-before", kit(pov))
        placement = dict(token.split("=", 1) for token in placed.split() if "=" in token)
        expected_slots = int(placement["kit_slots"])
        received_slots = sum(item.get("count", 0) > 0 for item in before)
        check(expected_slots > 0 and received_slots == expected_slots,
              f"PovRed kit has {received_slots} occupied slots; server declared {expected_slots}")
        shot(pov, "PovRed-equipped")
        shot(cam, "CamSpec-spectator")
        report["checks"]["join_and_kit"] = True
        record("pack-statuses", pack_statuses)
        report["checks"]["resource_pack"] = pack_loaded_once_per_connection(pack_statuses)
        check(report["checks"]["resource_pack"],
              "each Java client connection must report one SuccessfullyLoaded")
        console("kill PovRed")
        state_until(pov, lambda s: s.get("player", {}).get("health", 20) <= 0, "death")
        shot(pov, "PovRed-death")
        pov.call_tool("minecraft_respawn", {"timeout_seconds": 60})
        server_line("Battle live respawned: PovRed")
        if args.late_capture:
            # Keep the respawn/kit probe above unprotected. This effect covers
            # only the disposable PovRed's pre-capture work.
            console(f"effect give PovRed minecraft:resistance {args.duration + 240} 4 true")
        state_until(pov, lambda s: s.get("in_play") and s.get("player", {}).get("health", 0) > 0, "respawn")
        after = record("kit-after", kit(pov))
        check(kit_identity(before) == kit_identity(after), "battle kit changed across respawn")
        shot(pov, "PovRed-respawn-kit")
        report["checks"]["respawn_same_kit"] = True
        entities = record("entities", pov.call_tool("minecraft_list_entities", {"radius": 128, "limit": 512}))["entities"]
        check(any(e.get("main_hand", {}).get("item_model", "").startswith("krasnokamen_battle:") for e in entities),
              "received battle equipment observation missing (no visual claim from default stacks)")
        # Keep a received target when present. At a spear-rank spawn the nearest
        # 512 can instead hide the rear halberd rank, so move the observer there.
        weapon_entities = entities
        halberds = [e for e in weapon_entities if e.get("main_hand", {}).get("item_model") == "krasnokamen_battle:iron_halberd"
                    and e.get("entity_type") != "minecraft:player"]
        if not halberds:
            player = live_player(runtime.current_client_state(pov, 30), "rear-rank-camera")
            rear_x, rear_z = player["x"] + 32, player["z"] + 24
            console(f'tp CamSpec {rear_x} {player["y"] + 10} {rear_z} 45 25')
            state = state_until(cam, lambda s: abs(s.get("player", {}).get("x", 0) - rear_x) < 1, "rear-rank-camera")
            deadline = time.monotonic() + 30
            while not halberds:
                weapon_entities = cam.call_tool("minecraft_list_entities", {"radius": 64, "limit": 512})["entities"]
                halberds = [e for e in weapon_entities if e.get("main_hand", {}).get("item_model") == "krasnokamen_battle:iron_halberd"
                            and e.get("entity_type") != "minecraft:player"]
                if not halberds:
                    state = runtime.next_client_state(cam, state, deadline)
        record("halberd-camera-entities", weapon_entities)
        halberd = record("halberd-camera-target", min(halberds, key=lambda g: sum(
            (e["x"] - g["x"]) ** 2 + (e["z"] - g["z"]) ** 2 < 4 for e in weapon_entities)))
        console(f'tp CamSpec {halberd["x"] + 4} {halberd["y"] + 2} {halberd["z"] - 4} 45 25')
        state_until(cam, lambda s: abs(s.get("player", {}).get("x", 0) - (halberd["x"] + 4)) < 1
                    and s["player"].get("level_has_chunk"), "halberd-camera")
        cam.call_tool("minecraft_wait_ticks", {"ticks": 20})
        shot(cam, "models-halberd")
        horse = record("horse", pov.call_tool("minecraft_wait_for_visible_entity",
                       {"entity_type": "minecraft:horse", "radius": 128, "timeout_seconds": 30}))
        console(f'tp CamSpec {horse["x"] - 5} {horse["y"] + 5} {horse["z"] - 5} -45 35')
        state_until(cam, lambda s: abs(s.get("player", {}).get("x", 0) - (horse["x"] - 5)) < 1
                    and s["player"].get("level_has_chunk"), "horse-camera")
        cam.call_tool("minecraft_wait_ticks", {"ticks": 20})
        nearby = record("horse-camera-entities", cam.call_tool("minecraft_list_entities", {"radius": 24, "limit": 256}))["entities"]
        horses = {e["entity_id"]: e for e in nearby if e["entity_type"] == "minecraft:horse"}
        riders = [e for e in nearby if e.get("vehicle_id") in horses]
        check(riders, "no received horse/rider vehicle link near the horse camera")
        rider = riders[0]
        mount = horses[rider["vehicle_id"]]
        record("horse-rider-pair", {"horse": mount, "rider": rider})
        face_target(cam, mount, "horse-final-frame", 1.8)
        shot(cam, "models-horses-riders")
        errors = record("model-load-errors", battle_model_errors([artifact / f"{name}.log" for name in ("PovRed", "CamSpec")]))
        report["checks"]["battle_models_loaded"] = not any(errors.values())
        check(report["checks"]["battle_models_loaded"], "Java rejected battle models; see model-load-errors")
        deadline = time.monotonic() + 90
        attacks = []
        unreachable, approaches = set(), []
        while len(attacks) < 8:
            # A 15 s approach after the deadline has nearly run out reports "no blue target reached"
            # when the truth is "the approach budget ran out": bound each call by what is left.
            remaining = deadline - time.monotonic()
            check(remaining > 0, f"no blue target reached within the live combat deadline on seed {args.seed}"
                  + (f" (approaches: {len(approaches)}, unreachable candidates: {len(unreachable)})" if approaches else ""))
            entities = pov.call_tool("minecraft_list_entities", {"radius": 16, "limit": 512})["entities"]
            blue = [e for e in entities if e.get("off_hand", {}).get("item_model") == "krasnokamen_battle:blue_heater_shield"
                    and e.get("health", 0) > 0 and e.get("vehicle_id") is None
                    and e["entity_id"] not in unreachable]
            if not blue:
                state = runtime.current_client_state(pov, 90)
                if args.late_capture:
                    try:
                        runtime.next_client_state(pov, state, deadline)
                    except TimeoutError as error:
                        # Preserve the timeout in evidence; the top of the loop raises the
                        # combat-deadline assertion rather than hiding it as a client wait error.
                        record("combat-deadline-expired", {"error": str(error),
                               "approaches": len(approaches), "unreachable": len(unreachable)})
                else:
                    runtime.next_client_state(pov, state, deadline)
                continue
            target = blue[0]
            before_approach = None
            if args.late_capture:
                arena = prepare_combat_arena(console, target)
                state_until(pov, lambda s: abs(live_player(s, "combat-arena")["x"] - arena[0]) < 0.5
                            and abs(live_player(s, "combat-arena")["y"] - arena[1]) < 0.5
                            and abs(live_player(s, "combat-arena")["z"] - arena[2]) < 0.5, "combat-arena")
                before_approach = pov.call_tool("minecraft_observe")
                entities = pov.call_tool("minecraft_list_entities", {"radius": 16, "limit": 512})["entities"]
                target = next((e for e in entities if e["entity_id"] == target["entity_id"]), None)
                check(target is not None,
                      "java-battle-end-camera setup failed: navigation target not observed after arena placement")
                distance = require_navigation_start(before_approach["player"], target)
                record("navigation-start", {"distance": distance,
                       "player": before_approach["player"], "target": target})
            if args.late_capture or target["distance"] > 4:
                if before_approach is None:
                    before_approach = pov.call_tool("minecraft_observe")
                approached = pov.call_tool("minecraft_approach_entity", {
                    "entity_id": target["entity_id"], "timeout_seconds": approach_timeout(remaining)})
                approached["before"] = {"player": before_approach.get("player"), "target": target}
                after_approach = pov.call_tool("minecraft_observe")
                approached["after"] = after_approach
                approaches.append(approached)
                record("approaches", approaches)
                if not approached["in_reach"]:
                    # Match the existing survival scenario: cliffs are not an arrival.
                    player = after_approach.get("player")
                    if player is not None:
                        x, y, z = (math.floor(player[axis]) for axis in ("x", "y", "z"))
                        approached["terrain"] = pov.call_tool("minecraft_scan_blocks", {
                            "min_x": x - 4, "max_x": x + 4,
                            "min_y": y - 4, "max_y": y + 4,
                            "min_z": z - 4, "max_z": z + 4})
                        record("approaches", approaches)
                    unreachable.add(target["entity_id"])
                    continue
            attack = {key: target[key] for key in ("entity_id", "entity_uuid", "entity_type")}
            attack["timeout_seconds"] = 3
            try:
                attacks.append(pov.call_tool("minecraft_attack_entity_once", attack))
            except RuntimeError as error:
                # At most eight distinct attempts; moving/blocking enemies can deny a hit.
                # Retain that outcome, but no other MCP failure is acceptable.
                if "attack was not confirmed by entity damage or removal" not in str(error):
                    raise
                attacks.append({"confirmed": False, "target": target, "error": str(error)})
            record("attacks", attacks)
            pov.call_tool("minecraft_wait_ticks", {"ticks": 20})
            if attacks[-1].get("health_after", 20) < attacks[-1].get("health_before", 0):
                break
        record("attacks", attacks)
        shot(pov, "PovRed-hits")
        report["checks"]["target_health_falls"] = any(a.get("health_after", 20) < a.get("health_before", 0) for a in attacks)
        check(report["checks"]["target_health_falls"], "no received blue target health decrease")
        console("battle status")
        status = record("battle-status-after-hits", server_line("Battle running tick="))
        fields = dict(token.split("=", 1) for token in status.split() if "=" in token)
        report["checks"]["side_losses_grow"] = int(fields["side2"]) < 1500
        check(report["checks"]["side_losses_grow"], "blue side losses did not grow")

        def select_shield_camera():
            entities = pov.call_tool("minecraft_list_entities", {"radius": 64, "limit": 512})["entities"]
            blocking = record("blocking-entities", [e for e in entities if e.get("blocking")
                              and e.get("health", 0) > 0 and e.get("vehicle_id") is None
                              and e.get("off_hand", {}).get("item_model", "").endswith("_heater_shield")])
            check(blocking, "no received living raised battle shield state to capture")
            views = []
            for guard in blocking:
                angle = math.radians(guard["yaw"])
                x = guard["x"] - math.sin(angle) * 3 - math.cos(angle)
                z = guard["z"] + math.cos(angle) * 3 - math.sin(angle)
                clearance = min(((e["x"] - x) ** 2 + (e["z"] - z) ** 2 for e in entities
                                 if e["entity_id"] != guard["entity_id"]), default=float("inf"))
                density = sum((e["x"] - guard["x"]) ** 2 + (e["z"] - guard["z"]) ** 2 < 16 for e in entities)
                views.append((density, -clearance, guard, x, z))
            _, _, guard, camera_x, camera_z = min(views, key=lambda view: view[:2])
            guard_uuid = guard["entity_uuid"]
            camera_y, camera_yaw = guard["y"] + 3, math.degrees(
                math.atan2(camera_x - guard["x"], guard["z"] - camera_z))
            record("shield-camera-target", guard)
            console(f"tp CamSpec {camera_x} {camera_y} {camera_z} {camera_yaw} 45")

            def at_camera(s):
                camera = live_player(s, "shield-camera")
                return camera.get("level_has_chunk") and math.dist(
                    [camera["x"], camera["y"], camera["z"]], [camera_x, camera_y, camera_z]) < 0.5

            state = state_until(cam, at_camera, "shield-camera")
            deadline = time.monotonic() + 15
            while True:
                nearby = cam.call_tool("minecraft_list_entities", {"radius": 16, "limit": 128})["entities"]
                observed = next((e for e in nearby if e["entity_uuid"] == guard_uuid
                                 and e.get("health", 0) > 0 and e.get("blocking")), None)
                if observed is not None:
                    record("shield-capture-target", observed)
                    face_target(cam, observed, "shield-final-frame", 1.1)
                    return guard_uuid
                state = runtime.next_client_state(cam, state, deadline)

        def wait_capture_ready():
            marker = battle / "completion.ready"
            def ready():
                check(server.poll() is None, "java-battle-end-camera assertion failed: server_alive_before_capture")
                check("stop" not in (battle / "commands.txt").read_text().splitlines(),
                      "java-battle-end-camera assertion failed: server_alive_before_capture")
                return marker.is_file(), None
            runtime.wait_for_path_condition(marker, args.duration + 240, ready, process=server)
            state = record("PovRed-at-capture-cut", runtime.current_client_state(pov, 30))
            if state.get("screen", {}).get("class", "").endswith(".DeathScreen"):
                report["checks"]["pre_capture_setup"] = False
                raise RuntimeError("java-battle-end-camera assertion failed: pre_capture_setup (PovRed died before capture)")
            player = live_player(state, "PovRed-at-capture-cut")
            check(player["health"] > 0, "PovRed health update not settled at capture cut")
            report["checks"]["pre_capture_setup"] = True
            console("effect clear PovRed minecraft:resistance")
            ready()
            record("end-camera-ready", {"marker": str(marker), "server_alive": True})

        def final_capture():
            guard_uuid = select_shield_camera()
            path = shot(cam, "raised-shield-poses")
            report["checks"]["raised_shield_in_frame"] = False
            record("shield-frame-subject", captured_shield_subject(path, guard_uuid))
            report["checks"]["raised_shield_in_frame"] = True
            if args.late_capture:
                live_player(runtime.current_client_state(cam, 30), "end-camera-captured")
                report["checks"]["late_camera_capture"] = True
        complete_after_capture(battle, final_capture,
                               wait_capture_ready if args.late_capture else None)
        rc = server.wait(timeout=args.duration + 240)
        check(rc == 0, f"battle runner failed: {rc}")
        if args.hit_counter is not None:
            counter = subprocess.run([sys.executable, str(args.hit_counter), str(battle)],
                                     capture_output=True, text=True, check=True)
            (artifact / "povred-hits.json").write_text(counter.stdout)
            hits = record("server-damage-events", json.loads(counter.stdout))
            report["checks"]["server_damage_events"] = hits.get("soldier_hits", 0) > 0
        record("pack-statuses", pack_statuses)
        report["checks"]["resource_pack"] = pack_loaded_once_per_connection(pack_statuses)
        check(report["checks"]["resource_pack"],
              "each intended actor's connection must end in one successful pack load, without failures")
        report["functional_passed"] = all(report["checks"].values())
        return 0 if report["functional_passed"] else 1
    except Exception as error:
        report["error"] = f"{type(error).__name__}: {error}"
        if server is not None and server.poll() not in (None, 0):
            with (artifact / "battle-runner.log").open("rb") as stream:
                stream.seek(0, 2)
                stream.seek(max(0, stream.tell() - 4000))
                runner_tail = stream.read().decode(errors="replace").strip()
            if runner_tail:
                report["error"] += f"\nbattle-runner.log tail:\n{runner_tail}"
        for name, (_, client) in zip(("PovRed", "CamSpec"), clients):
            if client is not None:
                try:
                    state = record(name + "-failure-state", client.call_tool("minecraft_observe"))
                    if (name == "PovRed" and args.late_capture
                            and "respawn" in report["observations"]
                            and "end-camera-ready" not in report["observations"]
                            and state.get("screen", {}).get("class", "").endswith(".DeathScreen")):
                        report["checks"]["pre_capture_setup"] = False
                        report["error"] = ("RuntimeError: java-battle-end-camera assertion failed: pre_capture_setup"
                                           f" (PovRed died before capture): {error}")
                    path = artifact / "screenshots" / (name + "-failure.png")
                    client.call_tool("minecraft_screenshot", {"path": str(path)})
                    report["screenshots"].append(str(path))
                except Exception as capture_error:
                    report.setdefault("capture_errors", []).append(str(capture_error))
        print(report["error"], file=sys.stderr, flush=True)
        return 1
    finally:
        for process, client in reversed(clients):
            if client:
                client.close()
            runtime.stop_process(process, interrupt=True)
        runtime.stop_process(server, interrupt=True)
        if proxy:
            proxy.close()
        runtime.stop_process(xvfb)
        if httpd:
            httpd.shutdown()
            httpd.server_close()
        for log in logs:
            log.close()
        (artifact / "java-battle.json").write_text(json.dumps(report, indent=2) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, required=True)
    parser.add_argument("--artifact-dir", type=Path, required=True)
    parser.add_argument("--platform", choices=("fabric", "neoforge"), required=True)
    parser.add_argument("--pin", type=Path, required=True)
    parser.add_argument("--recorder", type=Path, required=True)
    parser.add_argument("--recorder-data", type=Path, required=True)
    parser.add_argument("--world", type=Path, required=True)
    parser.add_argument("--pack-root", type=Path, required=True)
    parser.add_argument("--hit-counter", type=Path,
                        help="verify server damage events with the external performance counter")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--duration", type=int, default=150)
    parser.add_argument("--late-capture", action="store_true",
                        help="wait for completion.ready before the final screenshot and completion.done")
    parser.add_argument("--pack-preference", choices=("prompt", "enabled"), default="enabled")
    args = parser.parse_args()
    if not args.late_capture and args.hit_counter is None:
        parser.error("--hit-counter is required for a non-camera battle")
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
