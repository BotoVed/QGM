#!/bin/bash
# usage: tap.sh x y (координаты в dp*2 = px)
sshpass -p 'boss!@' ssh -o StrictHostKeyChecking=no boss@192.168.10.199 "~/android-sdk/platform-tools/adb shell input tap $1 $2"
