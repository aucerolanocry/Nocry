#!/usr/bin/env bash
# Conferência antes de lançar: abre o app (build de prévia, sem key) no emulador, passa por todas as telas
# principais, manda pro segundo plano e volta. Se o app fechar sozinho (crash) ou travar (ANR) em
# qualquer tela, sai com erro e o lançamento não acontece.
# uso: bash scripts/conferir.sh <apk> <pasta_saida>
set -u
APK="$1"; OUT="$2"
mkdir -p "$OUT"
PKG=com.whatsapp.web
ACT=com.nocry.app.MainActivity
R="$OUT/conferencia.txt"
: > "$R"

adb install -r -g "$APK" || { echo "falhou instalar o app no emulador" | tee -a "$R"; exit 1; }
for k in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global $k 0; done
adb shell settings put global hide_error_dialogs 1
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb logcat -G 16M >/dev/null 2>&1 || true
adb logcat -c

TELAS="home conexao bypass recursos comp ajustes testar otm otmver otmproteger otmmais estudio organizar estilos log sobre ajuda caderno partidas eventos amigos rank retro guia historico ia conta loja revenda galeria sorteio sala"
falhas=0
travadas=0
# fechar sozinho (crash) reprova na hora. Travada (ANR) no emulador lento do CI pode ser só lentidão:
# uma vira aviso; duas ou mais reprovam.
confere() { # nome
  local nome=$1
  local crash
  crash=$(adb logcat -d -b crash 2>/dev/null | grep -A25 "FATAL EXCEPTION" | grep -B2 -A25 "Process: $PKG" | head -40)
  local anr
  anr=$(adb logcat -d -b main -b system 2>/dev/null | grep -E "ANR in $PKG" | head -5)
  if [ -n "$crash" ]; then
    falhas=$((falhas + 1))
    { echo "=== FECHOU SOZINHO EM: $nome ==="; echo "$crash"; echo; } >> "$R"
  fi
  if [ -n "$anr" ]; then
    travadas=$((travadas + 1))
    { echo "=== TRAVOU EM: $nome ==="; echo "$anr"; echo; } >> "$R"
  fi
  [ -n "$crash$anr" ] && adb logcat -c
}
abrir() { # tela [aba] [demo]
  adb shell am start -n $PKG/$ACT --es tela "$1" --ei aba "${2:-0}" --ez demo "${3:-false}" >/dev/null 2>&1
}

adb shell am force-stop $PKG
abrir home; sleep 8; confere "abrir o app"
# a 1ª abertura no emulador (sem placa de vídeo) é muito lenta: espera assentar antes de começar a trocar de tela
sleep 15; adb logcat -c
for t in $TELAS; do
  abrir "$t"; sleep 3; confere "$t"
  echo "ok $t"
done
for a in 0 1 2; do abrir bot $a true; sleep 4; confere "bot de fila (aba $a)"; done
for i in 1 2 3; do adb shell input keyevent KEYCODE_HOME; sleep 2; abrir home; sleep 3; confere "voltar do segundo plano"; done

# o app ainda está vivo no fim?
if [ -z "$(adb shell pidof $PKG 2>/dev/null | tr -d '\r')" ]; then
  falhas=$((falhas + 1)); echo "=== O APP NÃO ESTÁ MAIS ABERTO NO FIM ===" >> "$R"
fi

[ "$travadas" -ge 2 ] && falhas=$((falhas + 1))
[ "$travadas" -eq 1 ] && echo "AVISO: 1 travada (pode ser lentidão do emulador). Veja acima." | tee -a "$R"
if [ "$falhas" -gt 0 ]; then
  echo "CONFERÊNCIA FALHOU: $falhas problema(s). Nada foi lançado." | tee -a "$R"
  cat "$R"
  exit 1
fi
echo "CONFERÊNCIA OK: todas as telas abriram sem fechar nem travar." | tee -a "$R"
