// Bot do WhatsApp do NOCRY (roda no Termux, conectado no WhatsApp do dono como "aparelho conectado").
// Quando um ADM manda ".c" num grupo ligado no NOCRY, pede pro NOCRY criar a sala no FF e responde com o ID e a senha.
// Conversa com o NOCRY só pelo próprio celular (127.0.0.1), com a senha que o NOCRY gerou (config.json).
// Versão do arquivo: o NOCRY manda este arquivo de novo toda vez que o bot liga (iniciar.sh).
import makeWASocket, { useMultiFileAuthState, DisconnectReason, Browsers, isJidGroup, areJidsSameUser, normalizeMessageContent, jidNormalizedUser } from '@whiskeysockets/baileys'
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
let aberto = false       // conectado no WhatsApp agora
const metaCache = new Map()      // grupo -> { meta, em }
const nomes = new Map()          // grupo -> nome (a lista que o NOCRY mostra)
let ultimaLista = 0              // pedir a lista toda de grupos é caro: o WhatsApp bloqueia quem pede demais

const dorme = (ms) => new Promise(r => setTimeout(r, ms))

async function grupoMeta(jid) {
  const c = metaCache.get(jid)
  if (c && Date.now() - c.em < 60_000) return c.meta
  try {
    const meta = await sock.groupMetadata(jid)
    metaCache.set(jid, { meta, em: Date.now() })
    return meta
  } catch (e) {
    if (c) return c.meta          // sem resposta agora: usa a última lista de ADMs que tinha
    throw e
  }
}

// só manda depois de ter a lista inteira uma vez (senão apagaria os grupos que o NOCRY já conhece)
let temLista = false
const enviarNomes = () => temLista ? nocry('/grupos', { grupos: [...nomes].map(([id, nome]) => ({ id, nome })) }).catch(() => {}) : null

/** a lista toda só na 1ª conexão e no máximo a cada 20 min; mudanças chegam pelos avisos do WhatsApp */
async function mandarGrupos() {
  if (Date.now() - ultimaLista < 20 * 60_000) return
  ultimaLista = Date.now()
  try {
    const todos = await sock.groupFetchAllParticipating()
    nomes.clear()
    for (const g of Object.values(todos)) {
      nomes.set(g.id, g.subject || g.id)
      metaCache.set(g.id, { meta: g, em: Date.now() })
    }
    temLista = true
    await enviarNomes()
  } catch (e) {
    log('não consegui ler os grupos: ' + e.message)
    ultimaLista = Date.now() - 15 * 60_000     // tenta de novo em uns 5 min
  }
}

function ehAdm(meta, quem, alt) {
  const p = meta.participants.find(x =>
    [x.id, x.lid, x.phoneNumber].some(a => a && ((quem && areJidsSameUser(a, quem)) || (alt && areJidsSameUser(a, alt)))))
  return !!p && (p.admin === 'admin' || p.admin === 'superadmin')
}

// ---------- fila de salas (uma por vez, até 3 esperando) ----------
const fila = []
let criando = false

/** manda no grupo: se a conexão caiu, espera voltar (até 1 min) e tenta de novo, até 3 vezes */
async function enviar(jid, conteudo, m) {
  for (let i = 1; i <= 3; i++) {
    const fim = Date.now() + 60_000
    while (!aberto && Date.now() < fim) await dorme(1000)
    if (!aberto) continue
    try {
      await sock.sendMessage(jid, conteudo, m ? { quoted: m } : {})
      if (i > 1) log(`respondi no grupo na ${i}ª tentativa`)
      return true
    } catch (e) {
      log(`não consegui responder (${i}ª tentativa): ${e.message}`)
      await dorme(4000)
    }
  }
  log('desisti de responder no grupo depois de 3 tentativas')
  return false
}

// ---------- as mensagens (o NOCRY manda a linha das regras e o que o dono ligou) ----------
const arroba = (q) => '@' + String(q || '').split('@')[0].split(':')[0]
const opcoes = () => config.msg || {}

const msgCriando = (q) => ({
  text: `⏳ *CRIANDO SUA SALA NOCRY...*\nSegura aí ${arroba(q)}, já já sai 🎮`,
  mentions: q ? [q] : []
})

const msgFila = (q) => ({
  text: `⏳ *JÁ TEM UMA SALA SAINDO*\nA sua é a próxima, ${arroba(q)} 🎮`,
  mentions: q ? [q] : []
})

const msgFilaCheia = (q) => ({
  text: `⏳ *FILA CHEIA*\nJá tem 3 salas na fila. Manda .c de novo daqui a pouco 🙏`,
  mentions: []
})

async function msgPronta(jid, q, id, senha) {
  const o = opcoes()
  const regras = String(o.regras ?? '').trim()
  let marcar = q ? [q] : []
  // marca todo mundo do grupo sem encher a mensagem de @ (quem estiver no grupo recebe o aviso)
  if (o.marcarTodos !== false) {
    try {
      const meta = await grupoMeta(jid)
      marcar = [...new Set([...marcar, ...meta.participants.map(p => p.id).filter(Boolean)])]
    } catch { /* sem a lista agora: marca só quem pediu */ }
  }
  const linhas = [
    '🎮 *SALA NOCRY PRONTA* ✅',
    '',
    `🆔 *ID:* ${id}`,
    `🔑 *SENHA:* ${senha || 'sem senha'}`,
    ''
  ]
  if (regras) linhas.push(regras)
  if (q) linhas.push(`👤 Pedido por ${arroba(q)}`)
  return { text: linhas.join('\n').trim(), mentions: marcar }
}

const msgErro = (motivo) => ({
  text: `❌ *NÃO DEU PRA CRIAR A SALA*\nMotivo: ${motivo}\nTenta de novo daqui a pouco 🙏`,
  mentions: []
})

// ---------- a sala da vez ----------
async function proxima() {
  if (criando || fila.length === 0) return
  criando = true
  const { jid, m, quem } = fila.shift()
  try {
    await enviar(jid, msgCriando(quem), m)
    log('criando sala pro grupo ' + jid)
    const r = await nocry('/sala', { grupo: jid, quem }, 240_000)
    if (r.ok) {
      const ok = await enviar(jid, await msgPronta(jid, quem, r.id, r.senha), m)
      // ID e senha sozinhos, cada um numa mensagem: é só segurar e copiar
      if (ok && opcoes().copiar !== false) {
        await enviar(jid, { text: String(r.id) })
        if (r.senha) await enviar(jid, { text: String(r.senha) })
      }
    } else await enviar(jid, msgErro(r.erro || 'erro desconhecido'), m)
  } catch (e) {
    await enviar(jid, msgErro('o NOCRY não respondeu'), m)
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
  const quem = m.key.participant || (m.key.fromMe && sock.user?.id ? jidNormalizedUser(sock.user.id) : null)
  const alt = m.key.participantAlt
  if (!m.key.fromMe) {
    let meta
    try { meta = await grupoMeta(jid) } catch (e) { log('não consegui ver os ADMs: ' + e.message); return }
    if (!ehAdm(meta, quem, alt)) return      // não é ADM: ignora calado
  }
  if (fila.length >= 3) { await enviar(jid, msgFilaCheia(quem), m); return }
  if (criando || fila.length > 0) await enviar(jid, msgFila(quem), m)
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
      aberto = true
      estado('conectado', { eu: (sock.user?.id || '').split(':')[0].split('@')[0] })
      mandarGrupos()
    }
    if (connection === 'close') {
      aberto = false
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
  // nome mudou ou entrou num grupo novo: atualiza só esse (sem pedir a lista toda de novo)
  sock.ev.on('groups.update', (l) => {
    let mudou = false
    for (const g of l || []) if (g.id && g.subject) { nomes.set(g.id, g.subject); mudou = true }
    if (mudou) enviarNomes()
  })
  sock.ev.on('groups.upsert', (l) => {
    for (const g of l || []) if (g.id) { nomes.set(g.id, g.subject || g.id); metaCache.set(g.id, { meta: g, em: Date.now() }) }
    enviarNomes()
  })
}

// ---------- começo ----------
await lerConfig()
if (config.ligado === false) process.exit(0)
estado('ligando')
await conectar()

// a lista de grupos falhou (WhatsApp bloqueou por um tempo): tenta de novo de 5 em 5 min
setInterval(() => { if (aberto && !temLista) mandarGrupos() }, 5 * 60_000)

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
