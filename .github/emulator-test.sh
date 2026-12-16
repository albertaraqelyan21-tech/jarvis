#!/bin/bash
# Автотест Jarvis на эмуляторе: ставит отладочную сборку, выполняет команды, снимает скриншоты и журнал.
set -x
APK=android/app/build/outputs/apk/debug/app-debug.apk
PKG=am.jarvis.app
mkdir -p out
adb install -r -g "$APK"
adb shell appops set $PKG WRITE_SETTINGS allow
adb shell cmd notification allow_dnd $PKG
adb shell settings put secure enabled_accessibility_services $PKG/$PKG.JarvisAccessibilityService
adb shell settings put secure accessibility_enabled 1
adb logcat -c
adb shell am start -W -n $PKG/.MainActivity
sleep 10
shot(){ adb shell cmd statusbar collapse; sleep 1; adb exec-out screencap -p > "out/$1.png"; }
cmd(){ local b; b=$(printf '%s' "$1" | base64 -w0); adb shell am start -n $PKG/.MainActivity --es cmd64 "$b"; sleep "${2:-4}"; }
shot 01-start
cmd "Какой заряд батареи?"; cmd "Громкость на 30"; cmd "Громче"; cmd "Тише"
cmd "Запомни купить молоко"; cmd "Мои заметки"; cmd "Который час"; shot 02-chat
cmd "Включи фонарик"; cmd "Выключи фонарик"; cmd "Яркость на 40"; cmd "Ярче"
cmd "Беззвучный режим"; cmd "Режим вибрации"; cmd "Включи звук"
cmd "Включи не беспокоить"; cmd "Выключи не беспокоить"; shot 03-chat
cmd "Разбуди меня в семь тридцать" 7; shot 04-alarm
cmd "Таймер на две минуты" 7; shot 05-timer
cmd "Открой настройки" 5; shot 06-settings
cmd "Режим полёта" 5; shot 07-airplane
cmd "Домой" 4; shot 08-home
cmd "Открой Chrome" 7; shot 09-chrome
cmd "Открой уведомления" 4; adb exec-out screencap -p > out/10-notifications.png; adb shell cmd statusbar collapse
cmd "Сделай скриншот" 5; shot 11-screenshot
cmd "Найди на ютубе котики" 7; shot 12-youtube
cmd "Селфи" 6; shot 13-selfie
cmd "Пауза"; cmd "Следующая песня"
cmd "Что ты умеешь?" 4; shot 14-help
adb emu geo fix 44.5126 40.1772
cmd "Какая погода?" 8; cmd "Погода в Гюмри" 8; cmd "Курс доллара" 6; cmd "Кто такой Никола Тесла" 15
cmd "Сколько будет 15 процентов от 2400" 3; cmd "Посчитай 125 умножить на 8" 3; cmd "Подбрось монетку" 3; cmd "Брось кубик" 3
cmd "Где я" 8; cmd "Доброе утро" 12; shot 16-info
sleep 50; cmd "Нарисуй кота-астронавта в неоновом городе" 150; shot 18-image
sleep 50; cmd "Сними видео дракон летит над горами на закате" 240; shot 19-video
sleep 30; cmd "Привет, как тебя зовут?" 80; shot 17-free-ai
sleep 50; cmd "Расскажи короткий анекдот" 80; shot 20-free-ai2
adb shell am start -n $PKG/.MainActivity; sleep 2
adb shell input keyevent KEYCODE_BACK; adb shell am start -n $PKG/.MainActivity; sleep 2
adb shell am start -n $PKG/.MainActivity; sleep 3; shot 15-final
adb shell dumpsys activity activities | grep -iE "mResumedActivity|topResumed" > out/activities.txt || true
adb logcat -d > out/logcat.txt
grep -E "JarvisJS|FATAL|AndroidRuntime|am\.jarvis" out/logcat.txt > out/jarvis-log.txt || true
exit 0
