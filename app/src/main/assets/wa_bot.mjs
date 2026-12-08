// Bot do WhatsApp do NOCRY (roda no Termux, conectado no WhatsApp do dono como "aparelho conectado").
// Quando um ADM manda ".c" num grupo ligado no NOCRY, pede pro NOCRY criar a sala no FF e responde com o ID e a senha.
// Conversa com o NOCRY só pelo próprio celular (127.0.0.1), com a senha que o NOCRY gerou (config.json).
// Versão do arquivo: o NOCRY manda este arquivo de novo toda vez que o bot liga (iniciar.sh).
import makeWASocket, { useMultiFileAuthState, DisconnectReason, Browsers, isJidGroup, areJidsSameUser, normalizeMessageContent, jidNormalizedUser } from '@whiskeysockets/baileys'
import pino from 'pino'
import fs from 'node:fs'
import net from 'node:net'
import crypto from 'node:crypto'

const CFG = JSON.parse(fs.readFileSync('config.json', 'utf8'))
const BASE = `http://127.0.0.1:${CFG.porta}`
const AUTH = 'auth'
// a versão deste arquivo: o NOCRY compara com o bot que veio nele e, se for diferente, reinicia o bot com o novo
const VERSAO = crypto.createHash('sha1').update(fs.readFileSync(new URL(import.meta.url))).digest('hex')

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
  try { config = await nocry('/config?v=' + VERSAO + '&a=' + (aberto ? 1 : 0)) } catch { /* NOCRY fechado: tenta de novo */ }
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
  let c = metaCache.get(jid)
  if (c && !Array.isArray(c.meta?.participants)) { metaCache.delete(jid); c = undefined }   // sem a lista de pessoas: pede de novo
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
  const p = (meta?.participants || []).find(x =>
    [x.id, x.lid, x.phoneNumber].some(a => a && ((quem && areJidsSameUser(a, quem)) || (alt && areJidsSameUser(a, alt)))))
  return !!p && (p.admin === 'admin' || p.admin === 'superadmin')
}

// ---------- cada pedido uma vez só ----------
// quando o bot reconecta, o WhatsApp entrega de novo as mensagens recentes: sem isso o mesmo .cs criava sala várias vezes
const VISTOS = 'vistos.json'
let vistos = []
try { vistos = JSON.parse(fs.readFileSync(VISTOS, 'utf8')) } catch { vistos = [] }
const vistosSet = new Set(vistos)
function jaVi(id) {
  if (!id) return false
  if (vistosSet.has(id)) return true
  vistosSet.add(id); vistos.push(id)
  while (vistos.length > 500) vistosSet.delete(vistos.shift())
  try { fs.writeFileSync(VISTOS, JSON.stringify(vistos)) } catch { /* sem disco: fica só na memória */ }
  return false
}

// ---------- fila de salas (uma por vez, até 3 esperando) ----------
const fila = []
let criando = false

/** manda no grupo: se a conexão caiu, espera voltar (até 1 min) e tenta de novo, até 3 vezes. Devolve a mensagem mandada */
async function enviar(jid, conteudo, m) {
  let tireiTodos = false
  for (let i = 1; i <= 3; i++) {
    const fim = Date.now() + 60_000
    while (!aberto && Date.now() < fim) await dorme(1000)
    if (!aberto) continue
    try {
      const r = await sock.sendMessage(jid, conteudo, m ? { quoted: m } : {})
      if (i > 1) log(`respondi no grupo na ${i}ª tentativa`)
      if (tireiTodos) {
        // sem o @todos foi: era ele que o WhatsApp recusava (ex.: o número do bot não é ADM). Daqui pra frente vai só a marcação de cada um
        todosRecusado = true
        log('o WhatsApp não aceitou o @todos: mandei com a marcação de cada um')
      }
      return r || null
    } catch (e) {
      log(`não consegui responder (${i}ª tentativa): ${e.message}`)
      if (conteudo.mentionAll) {
        // tenta já sem o @todos (a marcação de cada um continua)
        conteudo = { ...conteudo, text: String(conteudo.text || '').replace('\n' + LINHA_TODOS, '') }; delete conteudo.mentionAll
        tireiTodos = true
        continue
      }
      await dorme(4000)
    }
  }
  log('desisti de responder no grupo depois de 3 tentativas')
  return null
}

/** troca o texto de uma mensagem que o bot já mandou (tudo numa mensagem só). Se não der, manda uma nova */
async function mudar(p, conteudo) {
  if (p.chave) {
    for (let i = 1; i <= 3; i++) {
      const fim = Date.now() + 60_000
      while (!aberto && Date.now() < fim) await dorme(1000)
      if (!aberto) continue
      try { await sock.sendMessage(p.jid, { ...conteudo, edit: p.chave }); return }
      catch (e) { log(`não consegui mudar a mensagem (${i}ª tentativa): ${e.message}`); await dorme(4000) }
    }
  }
  const r = await enviar(p.jid, conteudo, p.m)
  if (r?.key) p.chave = r.key
}

// ---------- as mensagens (o NOCRY manda a linha das regras e o que o dono ligou) ----------
const arroba = (q) => '@' + String(q || '').split('@')[0].split(':')[0]
const opcoes = () => config.msg || {}
const quemPediu = (p) => p.quem ? [p.quem] : []

/** a 1ª mensagem do pedido marca quem pediu; se o dono ligar "Marcar todos", avisa o grupo todo com o @todos do WhatsApp */
let todosRecusado = false
const LINHA_TODOS = '📢 @todos'
async function marcacao(p) {
  const base = quemPediu(p)
  if (opcoes().marcarTodos !== true) return { mentions: base, todos: false }
  let l = base
  try {
    const meta = await grupoMeta(p.jid)
    l = [...new Set([...base, ...meta.participants.map(x => x.id).filter(Boolean)])]
  } catch { /* sem a lista agora: o @todos ainda avisa */ }
  return { mentions: l, todos: !todosRecusado }
}

const linhaVant = (p, negrito) => p.vant ? [negrito ? `🎁 *VANTAGENS:* ${p.vant}` : `🎁 Vantagens: ${p.vant}`] : []

const LINHA = '━━━━━━━━━━━━'

const msgCriando = (p, mk) => ({
  text: ['⏳ *CRIANDO SUA SALA NOCRY...*', `👤 Pedido por ${arroba(p.quem)}`, ...linhaVant(p), ...(mk?.todos ? [LINHA_TODOS] : [])].join('\n'),
  mentions: mk?.mentions || quemPediu(p),
  ...(mk?.todos ? { mentionAll: true } : {})
})

const msgFila = (p, mk) => ({
  text: ['⏳ *NA FILA*', `A sua é a próxima, ${arroba(p.quem)} 🎮`, ...linhaVant(p), ...(mk?.todos ? [LINHA_TODOS] : [])].join('\n'),
  mentions: mk?.mentions || quemPediu(p),
  ...(mk?.todos ? { mentionAll: true } : {})
})

const msgFilaCheia = () => ({ text: '⏳ *FILA CHEIA*\nJá tem 3 salas na fila. Manda de novo daqui a pouco 🙏', mentions: [] })

/** a sala pronta: ID e senha, as regras (cada uma numa linha) e quem pediu, separados por linhas */
function msgPronta(p, id, senha) {
  const regras = String(opcoes().regras ?? '').split(/\s*·\s*/).map(x => x.trim()).filter(Boolean)
  const linhas = [
    '✅ *SALA NOCRY PRONTA*',
    LINHA,
    `🆔 *ID:* ${id}`,
    `🔑 *SENHA:* ${senha || 'sem senha'}`,
    ...linhaVant(p, true)
  ]
  if (regras.length) linhas.push(LINHA, ...regras)
  linhas.push(LINHA, `👤 Pedido por ${arroba(p.quem)}`)
  return { text: linhas.join('\n'), mentions: quemPediu(p) }
}

const msgErro = (p, motivo) => ({
  text: ['❌ *NÃO DEU PRA CRIAR A SALA*', LINHA, `📝 Motivo: ${motivo}`, ...linhaVant(p, true), LINHA, `👤 Pedido por ${arroba(p.quem)}`, 'Tenta de novo daqui a pouco 🙏'].join('\n'),
  mentions: quemPediu(p)
})

// ---------- salas que ficaram prontas enquanto o bot estava fechado ----------
const emAndamento = new Set()
let entregando = false
async function entregarPendentes() {
  if (entregando || !aberto) return
  entregando = true
  try {
    const { lista } = await nocry('/pendentes')
    for (const x of lista || []) {
      if (emAndamento.has(x.rid)) continue      // essa ainda está com a gente (a resposta já vem)
      const p = { jid: x.jid, chave: x.chave || null, quem: x.quem || null, vant: x.vant || '', m: null }
      await mudar(p, x.ok ? msgPronta(p, x.id, x.senha) : msgErro(p, x.erro || 'erro desconhecido'))
      await nocry('/entregue', { rid: x.rid }).catch(() => {})
      log('mostrei no grupo uma sala que ficou pronta com o bot fechado')
    }
  } catch { /* NOCRY fechado: tenta de novo depois */ }
  finally { entregando = false }
}

// ---------- a sala da vez ----------
async function proxima() {
  if (criando || fila.length === 0) return
  criando = true
  const p = fila.shift()
  try {
    // quem estava na fila já tem mensagem: ela vira "criando" (e depois a sala, tudo na mesma mensagem)
    if (p.chave) await mudar(p, msgCriando(p))
    else {
      const r = await enviar(p.jid, msgCriando(p, await marcacao(p)), p.m)
      if (r?.key) p.chave = r.key
    }
    log('criando sala pro grupo ' + p.jid + (p.vant ? ' com ' + p.vant : ''))
    // rid + a mensagem do grupo: se o Termux for fechado no meio, o NOCRY guarda a sala e o bot mostra quando voltar
    p.rid = crypto.randomBytes(6).toString('hex')
    emAndamento.add(p.rid)
    const r = await nocry('/sala', { grupo: p.jid, quem: p.quem, modelo: p.modelo, rid: p.rid, chave: p.chave, vant: p.vant }, 240_000)
    if (r.ok) {
      await mudar(p, msgPronta(p, r.id, r.senha))
      // o dono pode ligar: ID e senha sozinhos, cada um numa mensagem, pra copiar
      if (opcoes().copiar === true) {
        await enviar(p.jid, { text: String(r.id) })
        if (r.senha) await enviar(p.jid, { text: String(r.senha) })
      }
    } else await mudar(p, msgErro(p, r.erro || 'erro desconhecido'))
    await nocry('/entregue', { rid: p.rid }).catch(() => {})
  } catch (e) {
    await mudar(p, msgErro(p, 'o NOCRY não respondeu'))
    if (p.rid) nocry('/entregue', { rid: p.rid }).catch(() => {})
    log('erro na sala: ' + e.message)
  } finally {
    if (p.rid) emAndamento.delete(p.rid)
    criando = false
    setTimeout(proxima, 1500)
  }
}

/**
 * ".c" ou ".cs" = sala normal; com vantagens junta o código: ".cscp3cl4", ".cs cp3 cl4", ".ccl4".
 * Devolve o código (letras+número, em ordem) ou null se não for um pedido de sala (".com", ".csgo"...)
 */
function pedidoDeSala(txt) {
  const t = txt.trim().toLowerCase()
  if (!t.startsWith('.c')) return null
  const resto = (t.startsWith('.cs') ? t.slice(3) : t.slice(2)).replace(/[\s,+]/g, '')
  if (resto === '') return ''
  if (!/^([a-z]+[0-9]+)+$/.test(resto)) return null
  return [...new Set(resto.match(/[a-z]+[0-9]+/g))].sort().join('')
}

const nomeGrupo = (jid) => nomes.get(jid) || metaCache.get(jid)?.meta?.subject || 'sem nome'
let ultimoIlegivel = 0

async function tratar(m) {
  const jid = m.key?.remoteJid
  if (!jid || !isJidGroup(jid)) return
  const liberado = (config.grupos || []).includes(jid)
  // mensagem que o WhatsApp ainda não deixou o bot ler (falta a chave): avisa no registro (o WhatsApp manda de novo)
  if (liberado && !m.message && m.messageStubType === 2 && Date.now() - ultimoIlegivel > 60_000) {
    ultimoIlegivel = Date.now()
    log(`chegou uma mensagem no grupo ${nomeGrupo(jid)} que o bot ainda não conseguiu ler (o WhatsApp manda de novo)`)
    return
  }
  const c = normalizeMessageContent(m.message)
  const modelo = pedidoDeSala(c?.conversation || c?.extendedTextMessage?.text || '')
  if (modelo === null) return
  if (jaVi(jid + '|' + (m.key.id || ''))) return      // esse .cs já foi atendido (o WhatsApp entregou de novo)
  if (!liberado) { log(`recebi um .cs no grupo ${nomeGrupo(jid)}, mas ele não está liberado no NOCRY`); return }
  const quando = Number(m.messageTimestamp || 0) * 1000
  if (quando && Date.now() - quando > 120_000) {
    log(`ignorei um .cs antigo no grupo ${nomeGrupo(jid)} (de ${Math.round((Date.now() - quando) / 60_000)} min atrás)`)
    return
  }
  const quem = m.key.participant || (m.key.fromMe && sock.user?.id ? jidNormalizedUser(sock.user.id) : null)
  const alt = m.key.participantAlt
  if (!m.key.fromMe) {
    let meta
    try { meta = await grupoMeta(jid) } catch (e) { log('não consegui ver os ADMs: ' + e.message); return }
    if (!ehAdm(meta, quem, alt)) { log(`ignorei o .cs de ${arroba(quem)} no grupo ${nomeGrupo(jid)}: não é ADM`); return }
  }
  const p = { jid, m, quem, modelo, vant: modelo ? modelo.match(/[a-z]+[0-9]+/g).map(x => x.toUpperCase()).join(' · ') : '', chave: null }
  if (fila.length >= 3) { await enviar(jid, msgFilaCheia(), m); return }
  if (criando || fila.length > 0) {
    const r = await enviar(jid, msgFila(p, await marcacao(p)), m)
    if (r?.key) p.chave = r.key
  }
  fila.push(p)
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
      // "append" = chegou enquanto o bot estava conectando: atende também se tiver menos de 2 min
      if (type !== 'notify' && type !== 'append') continue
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
  if (config.pendentes > 0) entregarPendentes()
  // o dono pediu outro código (número novo ou o anterior venceu)
  if (config.versao !== versaoNumero && !sock?.authState?.creds?.registered) {
    if (parado) { parado = false; codigos = 0; conectar(); return }
    try { sock?.end(undefined) } catch {}
  }
}, 10_000)
