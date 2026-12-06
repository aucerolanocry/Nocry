// Bot do WhatsApp do NOCRY (roda no Termux, conectado no WhatsApp do dono como "aparelho conectado").
// Quando um ADM manda ".c" num grupo ligado no NOCRY, pede pro NOCRY criar a sala no FF e responde com o ID e a senha.
// Conversa com o NOCRY só pelo próprio celular (127.0.0.1), com a senha que o NOCRY gerou (config.json).
// Versão do arquivo: o NOCRY manda este arquivo de novo toda vez que o bot liga (iniciar.sh).
import makeWASocket, { useMultiFileAuthState, DisconnectReason, Browsers, isJidGroup, areJidsSameUser, normalizeMessageContent } from '@whiskeysockets/baileys'
import pino from 'pino'
import fs from 'node:fs'
import net from 'node:net'

const CFG = JSON.parse(fs.readFileSync('config.json', 'utf8'))
const BASE = `http://127.0.0.1:${CFG.porta}`
const AUTH = 'auth'

// ---------- conversa com o NOCRY ----------
async function nocry(caminho, corpo, ms = 10000) {
  const r = await fetch(BASE + caminho, {
    method: corpo === undefined ? 'GET' : 'POST',
    headers: { 'X-Nocry': CFG.token, 'Content-Type': 'application/json' },
    body: corpo === undefined ? undefined : JSON.stringify(corpo),
    signal: AbortSignal.timeout(ms)
  })
  return await r.json()
}
const log = (msg) => nocry('/log', { msg: String(msg).slice(0, 300) }).catch(() => {})
const estado = (e, extra = {}) => nocry('/estado', { estado: e, ...extra }).catch(() => {})

// ---------- uma cópia só (se o NOCRY pedir pra ligar de novo, a segunda sai) ----------
const trava = net.createServer()
trava.on('error', () => process.exit(0))
trava.listen(CFG.porta + 1, '127.0.0.1')

let config = { ligado: true, numero: '', grupos: [], versao: 0, sair: false }
async function lerConfig() {
  try { config = await nocry('/config') } catch { /* NOCRY fechado: tenta de novo */ }
  return config
}

// ---------- WhatsApp ----------
let sock = null
let pediuCodigo = false
let versaoNumero = -1
let codigos = 0          // códigos pedidos sem ninguém digitar
let parado = false       // esperando o dono pedir outro código no NOCRY
let saindo = false       // o dono mandou desconectar: não conecta de novo
const metaCache = new Map()      // grupo -> { meta, em }

async function grupoMeta(jid) {
  const c = metaCache.get(jid)
  if (c && Date.now() - c.em < 60_000) return c.meta
  const meta = await sock.groupMetadata(jid)
  metaCache.set(jid, { meta, em: Date.now() })
  return meta
}

async function mandarGrupos() {
  try {
    const todos = await sock.groupFetchAllParticipating()
    const grupos = Object.values(todos).map(g => ({ id: g.id, nome: g.subject || g.id }))
    for (const g of Object.values(todos)) metaCache.set(g.id, { meta: g, em: Date.now() })
    await nocry('/grupos', { grupos })
  } catch (e) { log('não consegui ler os grupos: ' + e.message) }
}

function ehAdm(meta, quem, alt) {
  const p = meta.participants.find(x =>
    [x.id, x.lid, x.phoneNumber].some(a => a && ((quem && areJidsSameUser(a, quem)) || (alt && areJidsSameUser(a, alt)))))
  return !!p && (p.admin === 'admin' || p.admin === 'superadmin')
}

// ---------- fila de salas (uma por vez, até 3 esperando) ----------
const fila = []
let criando = false

async function responder(jid, texto, m) {
  try { await sock.sendMessage(jid, { text: texto }, { quoted: m }) } catch (e) { log('não consegui responder: ' + e.message) }
}

async function proxima() {
  if (criando || fila.length === 0) return
  criando = true
  const { jid, m, quem } = fila.shift()
  try {
    log('criando sala pro grupo ' + jid)
    const r = await nocry('/sala', { grupo: jid, quem }, 240_000)
    if (r.ok) await responder(jid, `✅ Sala criada\nID: ${r.id}\nSenha: ${r.senha || 'sem senha'}`, m)
    else await responder(jid, `❌ Não deu pra criar a sala agora${r.erro ? ': ' + r.erro : ''}`, m)
  } catch (e) {
    await responder(jid, '❌ Não deu pra criar a sala agora: o NOCRY não respondeu', m)
    log('erro na sala: ' + e.message)
  } finally {
    criando = false
    setTimeout(proxima, 1500)
  }
}

async function tratar(m) {
  const jid = m.key?.remoteJid
  if (!jid || !isJidGroup(jid)) return
  if (!(config.grupos || []).includes(jid)) return
  const c = normalizeMessageContent(m.message)
  const txt = (c?.conversation || c?.extendedTextMessage?.text || '').trim().toLowerCase()
  if (txt !== '.c') return
  const quando = Number(m.messageTimestamp || 0) * 1000
  if (quando && Date.now() - quando > 120_000) return      // mensagem velha (chegou depois de reconectar): ignora
  const quem = m.key.participant || (m.key.fromMe ? sock.user?.id : null)
  const alt = m.key.participantAlt
  if (!m.key.fromMe) {
    let meta
    try { meta = await grupoMeta(jid) } catch (e) { log('não consegui ver os ADMs: ' + e.message); return }
    if (!ehAdm(meta, quem, alt)) return      // não é ADM: ignora calado
  }
  if (fila.length >= 3) { await responder(jid, '⏳ Já tem 3 salas na fila. Espere um pouco e mande de novo.', m); return }
  if (criando || fila.length > 0) await responder(jid, '⏳ Criando outra sala, a sua é a próxima', m)
  fila.push({ jid, m, quem })
  proxima()
}

async function conectar() {
  if (saindo || parado) return
  const { state, saveCreds } = await useMultiFileAuthState(AUTH)
  pediuCodigo = false
  if (config.versao !== versaoNumero) codigos = 0
  versaoNumero = config.versao
  sock = makeWASocket({
    auth: state,
    logger: pino({ level: 'silent' }),
    browser: Browsers.ubuntu('Chrome'),
    markOnlineOnConnect: false,      // o celular do dono continua recebendo as notificações
    syncFullHistory: false,
    cachedGroupMetadata: async (jid) => metaCache.get(jid)?.meta
  })
  sock.ev.on('creds.update', saveCreds)
  sock.ev.on('connection.update', async (u) => {
    const { connection, lastDisconnect, qr } = u
    // ainda não conectado: em vez do QR, pede o código de 8 letras pro número do dono
    if (qr && !pediuCodigo && !sock.authState.creds.registered) {
      const numero = String(config.numero || '').replace(/\D/g, '')
      if (!numero) { estado('sem_numero'); return }
      pediuCodigo = true
      codigos++
      try {
        const codigo = await sock.requestPairingCode(numero)
        estado('codigo', { codigo })
      } catch (e) { pediuCodigo = false; estado('erro', { msg: 'não consegui o código: ' + e.message }) }
    }
    if (connection === 'open') {
      estado('conectado', { eu: (sock.user?.id || '').split(':')[0].split('@')[0] })
      mandarGrupos()
    }
    if (connection === 'close') {
      const cod = lastDisconnect?.error?.output?.statusCode
      if (saindo) return
      if (cod === DisconnectReason.loggedOut) {
        fs.rmSync(AUTH, { recursive: true, force: true })
        parado = true
        estado('saiu')
        log('o WhatsApp tirou o bot dos aparelhos conectados')
      } else if (!sock.authState.creds.registered && codigos >= 4) {
        // ninguém digitou o código: para de pedir (o WhatsApp bloqueia quem pede demais)
        parado = true
        estado('codigo_expirou')
      } else {
        estado('reconectando', { msg: String(cod || '') })
        setTimeout(conectar, cod === DisconnectReason.restartRequired ? 500 : 4000)
      }
    }
  })
  sock.ev.on('messages.upsert', async ({ messages, type }) => {
    for (const m of messages) {
      if (type !== 'notify' && !(type === 'append' && m.key?.fromMe)) continue
      try { await tratar(m) } catch (e) { log('erro: ' + e.message) }
    }
  })
  sock.ev.on('group-participants.update', (ev) => metaCache.delete(ev.id))
  sock.ev.on('groups.update', () => { clearTimeout(conectar.tg); conectar.tg = setTimeout(mandarGrupos, 5000) })
  sock.ev.on('groups.upsert', () => { clearTimeout(conectar.tg); conectar.tg = setTimeout(mandarGrupos, 5000) })
}

// ---------- começo ----------
await lerConfig()
if (config.ligado === false) process.exit(0)
estado('ligando')
await conectar()

// a cada 10 s: o NOCRY ainda quer o bot? trocou o número? pediu pra desconectar?
setInterval(async () => {
  await lerConfig()
  if (config.ligado === false) {
    estado('desligado')
    try { sock?.end(undefined) } catch {}
    setTimeout(() => process.exit(0), 500)
    return
  }
  if (config.sair && !saindo) {
    saindo = true
    if (sock?.authState?.creds?.registered) { try { await sock.logout() } catch {} }
    try { sock?.end(undefined) } catch {}
    fs.rmSync(AUTH, { recursive: true, force: true })
    await nocry('/estado', { estado: 'saiu', saiu: true }).catch(() => {})
    log('desconectado do WhatsApp pelo NOCRY')
    return
  }
  if (saindo) return
  // o dono pediu outro código (número novo ou o anterior venceu)
  if (config.versao !== versaoNumero && !sock?.authState?.creds?.registered) {
    if (parado) { parado = false; codigos = 0; conectar(); return }
    try { sock?.end(undefined) } catch {}
  }
}, 10_000)
