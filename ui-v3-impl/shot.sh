#!/bin/bash
# usage: shot.sh <name>  — screencap с эмулятора VM126 на 147
name=$1
sshpass -p 'boss!@' ssh -o StrictHostKeyChecking=no boss@192.168.10.199 '~/android-sdk/platform-tools/adb shell screencap -p /sdcard/s.png && ~/android-sdk/platform-tools/adb shell cat /sdcard/s.png > /tmp/s.png'
sshpass -p 'boss!@' scp -o StrictHostKeyChecking=no boss@192.168.10.199:/tmp/s.png /home/boss/QGM/ui-v3-impl/$name.png
