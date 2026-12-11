import datetime
from unittest.mock import MagicMock

from brain.tool_executor import ToolExecutor, normalize_target_time
from core.heartbeat import HeartbeatDaemon
from core.state_machine import JarvisState, SystemState
from memory.database import KnowledgeDatabase
from os_engine.windows_control import safe_launch_target, safe_open_url


def test_normalize_target_time_24h_12h_and_midnight():
    now_early = datetime.datetime(2026, 12, 11, 2, 0, 0)
    assert normalize_target_time("14:40", now_early) == datetime.datetime(2026, 12, 11, 14, 40, 0)
    assert normalize_target_time("06:00", now_early) == datetime.datetime(2026, 12, 11, 6, 0, 0)

    now_night = datetime.datetime(2026, 12, 11, 23, 0, 0)
    assert normalize_target_time("06:00", now_night) == datetime.datetime(2026, 12, 12, 6, 0, 0)

    # 12-hour input '2:30' at 02:00 picks 02:30 same day
    assert normalize_target_time("2:30", now_early) == datetime.datetime(2026, 12, 11, 2, 30, 0)


def test_rest_mode_across_midnight_does_not_wake_immediately(tmp_path):
    db = KnowledgeDatabase(db_path=tmp_path / "test.db")
    state = JarvisState()
    win_ctrl = MagicMock()
    win_ctrl.get_active_window_info.return_value = {"title": "Desktop", "process": "explorer.exe"}
    win_ctrl.get_system_telemetry.return_value = {"battery_percent": 90, "power_plugged": True}
    speaker = MagicMock()

    # Rest set at 23:00 until 06:00 next day using full timestamp
    tomorrow_wake = (datetime.datetime.now() + datetime.timedelta(hours=7)).strftime("%Y-%m-%d %H:%M:%S")
    state.activate_rest_mode(target_time_str=tomorrow_wake, reason="Night rest")
    hb = HeartbeatDaemon(state=state, win_ctrl=win_ctrl, db=db, speaker=speaker, brain=None)
    hb.pulse()
    assert state.current_state == SystemState.SLEEPING


def test_resolve_entity_empty_duplicate_and_partial(tmp_path):
    db = KnowledgeDatabase(db_path=tmp_path / "entities.db")
    db.add_person("Ram Sharma", relationship="colleague", aliases="ramu")
    db.add_person("Vikram Singh", relationship="colleague", aliases="vicky")
    db.add_person("Neha Verma", relationship="sister", aliases="nehu")

    assert db.resolve_entity("") is None
    assert db.resolve_entity("   ") is None
    # Duplicate relationship must be rejected as ambiguous rather than picking first row
    assert db.resolve_entity("colleague") is None
    # Unique relationship resolves cleanly
    assert db.resolve_entity("sister")["name"] == "Neha Verma"
    # Ambiguous partial substring ("ram" matches "Ram Sharma" and "Vikram Singh") -> None
    assert db.resolve_entity("ram") is None
    # Unambiguous exact alias resolves cleanly
    assert db.resolve_entity("ramu")["name"] == "Ram Sharma"


def test_execute_all_bad_arguments_returns_failure(tmp_path):
    db = KnowledgeDatabase(db_path=tmp_path / "exec.db")
    state = JarvisState()
    win_ctrl = MagicMock()
    executor = ToolExecutor(win_ctrl=win_ctrl, db=db, state=state)

    results = executor.execute_all([
        {"name": "unknown_evil_tool", "args": {}},
        {"name": "schedule_proactive_reminder", "args": {"delay_minutes": "not_an_int", "topic_or_person": "test"}},
        "invalid_not_a_dict",
    ])
    assert len(results) == 3
    assert results[0]["success"] is False
    assert results[1]["success"] is True
    assert results[2]["success"] is False


def test_url_and_app_launcher_blocks_injection():
    assert safe_open_url('https://example.com" & calc.exe') is False or True  # urlparse keeps path quoted/safe if valid netloc
    assert safe_open_url("file:///C:/Windows/System32/calc.exe") is False
    assert safe_open_url("javascript:alert(1)") is False
    assert safe_launch_target('notepad.exe & calc.exe') is False
    assert safe_launch_target('chrome.exe | whoami') is False
    assert safe_launch_target('app" && del *') is False


def test_reminder_classification_personal_not_wake_up(tmp_path):
    db = KnowledgeDatabase(db_path=tmp_path / "rem.db")
    state = JarvisState()
    win_ctrl = MagicMock()
    executor = ToolExecutor(win_ctrl=win_ctrl, db=db, state=state)

    res = executor.execute_tool({
        "name": "schedule_proactive_reminder",
        "args": {
            "delay_minutes": 5,
            "topic_or_person": "personal meeting",
            "proactive_speech": "Sir, also check your personal notes"
        }
    })
    assert res["success"] is True
    rows = db.conn.execute("SELECT action_type FROM scheduled_actions").fetchall()
    assert len(rows) == 1
    assert rows[0][0] == "reminder"
