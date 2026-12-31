#!/bin/bash
export MSYS_NO_PATHCONV=1
ADB="/d/Program Files/Netease/MuMu Player 12/nx_main/adb.exe"
LOGFILE="/g/AVBox-xbox/tools/src_debug.log"
"$ADB" shell logcat -c
echo "logcat cleared at $(date)" >> "$LOGFILE"
$ADB logcat -s DetailViewModel:I ActivityManager:I chatty:I dalvikvm:I >> "$LOGFILE" &
echo "logcat pid=$! logging to $LOGFILE" >> "$LOGFILE"
