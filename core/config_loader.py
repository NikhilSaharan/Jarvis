"""Flat settings loader for config/settings.yaml."""
from pathlib import Path
import yaml

_SETTINGS_PATH = Path(__file__).resolve().parent.parent / "config" / "settings.yaml"


def load_flat_settings() -> dict:
    """Loads config/settings.yaml into a flat dict with safe defaults."""
    defaults = {
        "model": "gemini-3.1-flash-lite",
        "temperature": 0.6,
        "max_output_tokens": 250,
        "rate_limit_rpm": 15,
        "interval_seconds": 2,
        "battery_warning_threshold": 15,
        "idle_check_minutes": 45,
    }
    if not _SETTINGS_PATH.exists():
        return defaults
    try:
        raw = yaml.safe_load(_SETTINGS_PATH.read_text(encoding="utf-8")) or {}
        if not isinstance(raw, dict):
            return defaults
        for section in ("system", "voice", "brain", "heartbeat", "quarantine"):
            sub = raw.get(section)
            if isinstance(sub, dict):
                defaults.update(sub)
    except Exception as exc:
        print(f"[Settings] Failed to load settings.yaml: {exc}")
    return defaults
