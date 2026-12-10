DOMAIN = "herald"
PLATFORMS = ["notify", "binary_sensor", "sensor", "event", "update", "switch", "select", "number", "media_player"]
# Seconds a TV that was on may stay unreachable before HA raises the not_receiving repair.
NOT_RECEIVING_AFTER = 900
# Seconds the remote shortcut may stay off while set up and the TV is on before HA raises shortcut_off.
SHORTCUT_OFF_AFTER = 120
# HA asks an unreachable TV's Herald to start over ADB after this many seconds, at most every ADB_RESTART_EVERY s.
# Only for TVs with ADB updates and ADB restart enabled.
ADB_RESTART_AFTER = 120
ADB_RESTART_EVERY = 900
# Straight failed plays of one camera on Herald TVs before HA raises its camera repair.
CAMERA_FAILS_BEFORE_REPAIR = 3
SPEAKERS = "speakers"
PORT = 7979
MAX_CLIP = 4194304
MAX_IMAGE = 2097152
