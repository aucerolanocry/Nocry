#!/data/data/com.termux/files/usr/bin/bash
# Instala o bot do WhatsApp do NOCRY no Termux (roda uma vez só; o NOCRY manda este arquivo com a porta e a senha dele).
P=@PORTA@
T=@TOKEN@
D="$HOME/nocry-wa"
avisa() {
  curl -fsS -m 5 -X POST "http://127.0.0.1:$P/estado" -H "X-Nocry: $T" -H 'Content-Type: application/json' \
    -d "{\"estado\":\"$1\",\"msg\":\"$2\"}" >/dev/null 2>&1 || true
}
falhou() { echo; echo "DEU ERRO: $1"; echo "Tire um print desta tela e mande pro NOCRY."; avisa erro "$1"; exit 1; }

# tudo dentro de uma função: o bash lê o arquivo inteiro antes de começar (vem pelo "curl | bash",
# e um comando que lesse a entrada comeria o resto do script)
principal() {
echo "== NOCRY: instalando o bot do WhatsApp (leva de 2 a 5 minutos) =="
avisa instalando "instalando o Node no Termux"
echo "Instalando o Node (1 a 2 minutos)..."
pkg install -y nodejs-lts >/dev/null 2>&1 || pkg install -y nodejs >/dev/null 2>&1 || falhou "não consegui instalar o Node (veja se a internet está ok)"

mkdir -p "$D" && cd "$D" || falhou "não consegui criar a pasta"
printf '{"porta":%s,"token":"%s"}\n' "$P" "$T" > config.json
[ -f package.json ] || printf '{"name":"nocry-wa","private":true,"type":"module"}\n' > package.json

avisa instalando "baixando o bot (1 a 3 minutos)"
echo "Baixando o bot..."
npm install --no-audit --no-fund --legacy-peer-deps @whiskeysockets/baileys@7.1.0 pino@9 >npm.log 2>&1 || falhou "não consegui baixar o bot (npm). Veja $D/npm.log"
curl -fsS -m 30 "http://127.0.0.1:$P/bot.mjs?t=$T" -o bot.mjs || falhou "não consegui pegar o bot no NOCRY (deixe o NOCRY aberto)"

# o que o NOCRY chama pra ligar o bot (pega a versão nova do bot.mjs no NOCRY antes)
cat > iniciar.sh <<'FIM'
#!/data/data/com.termux/files/usr/bin/bash
export PATH="${PREFIX:-/data/data/com.termux/files/usr}/bin:$PATH"
D="$HOME/nocry-wa"
cd "$D" || exit 1
P=$(sed -n 's/.*"porta":\([0-9]*\).*/\1/p' config.json)
T=$(sed -n 's/.*"token":"\([^"]*\)".*/\1/p' config.json)
curl -fsS -m 15 "http://127.0.0.1:$P/bot.mjs?t=$T" -o bot.mjs.novo 2>/dev/null && [ -s bot.mjs.novo ] && mv -f bot.mjs.novo bot.mjs
[ -f bot.log ] && [ "$(wc -c < bot.log)" -gt 1000000 ] && tail -c 200000 bot.log > bot.log.1 && mv -f bot.log.1 bot.log
termux-wake-lock >/dev/null 2>&1
exec node bot.mjs >> bot.log 2>&1
FIM
chmod 700 iniciar.sh

# deixa o NOCRY ligar e desligar o bot sem você abrir o Termux
mkdir -p "$HOME/.termux"
F="$HOME/.termux/termux.properties"
if grep -q '^[# ]*allow-external-apps' "$F" 2>/dev/null; then
  sed -i 's/^[# ]*allow-external-apps.*/allow-external-apps = true/' "$F"
else
  echo 'allow-external-apps = true' >> "$F"
fi
termux-reload-settings >/dev/null 2>&1

avisa instalado "pronto"
echo
echo "PRONTO! Pode voltar pro NOCRY (pode fechar o Termux)."
nohup bash "$D/iniciar.sh" >/dev/null 2>&1 &
}
principal </dev/null
