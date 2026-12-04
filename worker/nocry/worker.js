// =====================================================================
//  NOCRY · servidor de keys
//  Cloudflare Worker + banco D1. Nada aqui tem segredo: os segredos
//  (OWNER_KEY e SIGN_KEY) ficam nas configurações do Worker.
// =====================================================================
const ENC = new TextEncoder();
const ALPHA = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
const DAY = 86400000;
const WINDOW = 10 * 60 * 1000; // janela do limite de tentativas erradas
const MAX_FAILS = 15; // tentativas erradas por IP dentro da janela
const ONLINE_MS = 150 * 1000; // sem ping ha mais que isso = offline (o app pinga a cada 60 s)
const SESSION_GAP = 5 * 60 * 1000; // sumiu por mais que isso = a proxima vez e uma sessao nova
const KEEP = 30 * DAY; // historico guardado por 30 dias
const OWNER_REC = { key: "OWNER", role: "owner", label: "aucerola", exp: null, max_dev: 99, revoked: 0 };
// eventos que o app pode mandar (o resto e ignorado)
const KINDS = ["bypass_on", "bypass_off", "bypass_aplicou", "bypass_restaurou", "modo_on", "modo_off", "recurso"];

let ready = false;
// atalhos pra IA e o ouvido responderem mais rápido: tabela criada só uma vez por instância, contagem de uso gravada depois da resposta
let iaTabelaOk = false;
let sttTabelaOk = false;
let vozTabelaOk = false;
let CTX = null;

let signKeyCache = null;

// ---------------------------------------------------------------- revogação geral (pedido do dono, 23/11/2026)
// Toda key criada ANTES deste instante (ms) é revogada, menos as de papel "owner". Roda uma vez só
// (marca na tabela meta). Antes copia a tabela keys pra keys_bak_<corte>, pra dar pra desfazer.
// A key de dono vem do secret OWNER_KEY (não está na tabela) e não é afetada.
// As keys criadas depois do corte não são afetadas.
// ---------------------------------------------------------------- troca da key de dono pelo app (pedido do dono, 23/11/2026)
// Só com o código de uso único que o dono recebeu (aqui fica só o sha256 dele, o código não está no repositório).
// Vale até TROCA_DONO_ATE e uma vez só. Depois de trocada, a key nova fica no banco (só o sha256) e a do
// secret OWNER_KEY deixa de valer como dono.
const TROCA_DONO_HASH = "e7989a44eb8d3a19403a3c39f4f4681e719342d7ed47f20a16ee7fd056647632";
const TROCA_DONO_ATE = 1795624486068;

const REVOGAR_ATE = 1795451192635;
let revogacaoVista = false;
let ultimaLimpeza = 0;

// ---------------------------------------------------------------- util
function json(o, status) {
  return new Response(JSON.stringify(o), {
    status: status || 200,
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" },
  });
}

function clean(s, n) {
  return String(s == null ? "" : s).replace(/[\u0000-\u001f\u007f]/g, "").trim().slice(0, n);
}

function normKey(k) {
  return String(k == null ? "" : k).trim().toUpperCase().replace(/\s+/g, "");
}

function toInt(v, def) {
  const n = parseInt(v, 10);
  return isNaN(n) ? def : n;
}

function clamp(n, lo, hi) {
  return Math.min(hi, Math.max(lo, n));
}

function b64(buf) {
  const a = new Uint8Array(buf);
  let s = "";
  for (let i = 0; i < a.length; i++) s += String.fromCharCode(a[i]);
  return btoa(s);
}

async function sha256hex(s) {
  const d = await crypto.subtle.digest("SHA-256", ENC.encode(s));
  return Array.from(new Uint8Array(d)).map((b) => b.toString(16).padStart(2, "0")).join("");
}

// comparacao em tempo constante
function ctEq(a, b) {
  const x = ENC.encode(String(a));
  const y = ENC.encode(String(b));
  let d = x.length ^ y.length;
  const n = Math.max(x.length, y.length);
  for (let i = 0; i < n; i++) d |= (x[i] || 0) ^ (y[i] || 0);
  return d === 0;
}

function randomKey() {
  const a = new Uint8Array(12);
  crypto.getRandomValues(a);
  let s = "";
  for (let i = 0; i < 12; i++) {
    s += ALPHA[a[i] % 32];
    if (i === 3 || i === 7) s += "-";
  }
  return "NOCRY-" + s;
}

function ownerKey(env) {
  const k = normKey(env.OWNER_KEY || "");
  return k.length >= 8 ? k : "";
}

// ---------------------------------------------------------------- banco
async function revogacaoGeral(env) {
  if (revogacaoVista || !REVOGAR_ATE) return;
  await env.DB.prepare("CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT NOT NULL)").run();
  const feito = await env.DB.prepare("SELECT v FROM meta WHERE k = 'revogar_ate'").first();
  if (!feito || feito.v !== String(REVOGAR_ATE)) {
    await env.DB.batch([
      env.DB.prepare("CREATE TABLE IF NOT EXISTS keys_bak_" + REVOGAR_ATE + " AS SELECT * FROM keys"),
      env.DB.prepare("UPDATE keys SET revoked = 1 WHERE role != 'owner' AND revoked = 0 AND created_at < ?").bind(REVOGAR_ATE),
      env.DB.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('revogar_ate', ?)").bind(String(REVOGAR_ATE)),
    ]);
    console.log("revogacao geral feita (corte " + REVOGAR_ATE + ")");
  }
  revogacaoVista = true;
}

// key de dono trocada pelo app: sha256 dela no banco (vazio = vale a do secret OWNER_KEY)
// configurações globais (manutenção, hora marcada, aviso, key do dono): o ping de cada app lia isso 4 vezes
// por minuto. Agora é 1 leitura a cada 10 s por instância do servidor; quem muda limpa na hora (metaLimpa).
let META = null, META_T = 0;
async function metaTudo(env) {
  const now = Date.now();
  if (META && now - META_T < 10000) return META;
  const m = {};
  const rows = (await env.DB.prepare("SELECT k, v FROM meta WHERE k IN ('manutencao', 'manut_em', 'aviso', 'owner_key_hash')").all()).results;
  for (const r of rows) m[r.k] = r.v;
  META = m; META_T = now;
  return m;
}
function metaLimpa() { META = null; GLOB = null; }

async function donoTrocado(env) {
  try {
    const v = (await metaTudo(env)).owner_key_hash;
    return v ? String(v) : "";
  } catch (e) {
    return "";
  }
}

// essa key é a de dono?
async function ehDono(env, key) {
  const k = normKey(key);
  if (k.length < 8) return false;
  const h = await donoTrocado(env);
  if (h) return ctEq(await sha256hex(k), h);
  const ok = ownerKey(env);
  return ok !== "" && ctEq(k, ok);
}

// modo manutenção: o dono liga/desliga pelo painel. Quando ligado, todos menos o dono ficam travados.
async function emManutencao(env) {
  try {
    const m = await metaTudo(env);
    if (String(m.manutencao) === "1") return true;
    // manutenção marcada: quando chega a hora, liga sozinha
    const em = Number(m.manut_em) || 0;
    if (em && Date.now() >= em) {
      await env.DB.batch([
        env.DB.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('manutencao', '1')"),
        env.DB.prepare("DELETE FROM meta WHERE k = 'manut_em'")
      ]);
      metaLimpa();
      return true;
    }
    return false;
  } catch (e) {
    return false;
  }
}

/** hora marcada pra manutenção (ms), ou 0 */
async function manutMarcada(env) {
  try {
    return Number((await metaTudo(env)).manut_em) || 0;
  } catch (e) {
    return 0;
  }
}

// aviso do dono: aparece numa faixa no início do app de todo mundo
async function avisoAtual(env) {
  try {
    const v = (await metaTudo(env)).aviso;
    if (!v) return null;
    const a = JSON.parse(v);
    return a && a.texto ? { id: a.id, texto: a.texto } : null;
  } catch (e) {
    return null;
  }
}

/** confere key + aparelho de um pedido do app (igual ao ping). Devolve {rec, dev, owner} ou {erro: Response} */
async function appAuth(env, b, ip, now) {
  const key = normKey(b.key);
  const dev = clean(b.dev, 128).toLowerCase();
  if (!/^[A-Z0-9-]{4,64}$/.test(key) || !/^[a-f0-9]{16,128}$/.test(dev)) {
    await addFail(env, ip, now);
    return { erro: json({ ok: false, reason: "invalid" }) };
  }
  const isOwner = await ehDono(env, key);
  const rec = isOwner ? OWNER_REC : await env.DB.prepare("SELECT key, role, exp, revoked FROM keys WHERE key = ?").bind(key).first();
  if (!rec) {
    await addFail(env, ip, now);
    return { erro: json({ ok: false, reason: "invalid" }) };
  }
  if (rec.revoked) return { erro: json({ ok: false, reason: "revoked" }) };
  if (rec.exp && rec.exp < now) return { erro: json({ ok: false, reason: "expired" }) };
  const d = await env.DB.prepare("SELECT blocked FROM devices WHERE key = ? AND dev = ?").bind(rec.key, dev).first();
  if (!d) return { erro: json({ ok: false, reason: "invalid" }) };
  if (d.blocked) return { erro: json({ ok: false, reason: "blocked" }) };
  if (!isOwner && (await emManutencao(env))) return { erro: json({ ok: false, reason: "manutencao" }) };
  return { rec, dev, owner: isOwner };
}

const CODIGO_LETRAS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
function novoCodigo() {
  const a = new Uint8Array(6);
  crypto.getRandomValues(a);
  let s = "";
  for (const x of a) s += CODIGO_LETRAS[x % CODIGO_LETRAS.length];
  return s;
}

async function init(env) {
  if (ready) return;
  await env.DB.batch([
    env.DB.prepare("CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT NOT NULL)"),
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS keys (key TEXT PRIMARY KEY, role TEXT NOT NULL DEFAULT 'user', label TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, created_by TEXT NOT NULL DEFAULT '', exp INTEGER, max_dev INTEGER NOT NULL DEFAULT 1, revoked INTEGER NOT NULL DEFAULT 0)"
    ),
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS devices (key TEXT NOT NULL, dev TEXT NOT NULL, brand TEXT, model TEXT, android TEXT, sdk INTEGER, app TEXT, lang TEXT, ip TEXT, country TEXT, first_seen INTEGER, last_seen INTEGER, n INTEGER NOT NULL DEFAULT 1, blocked INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (key, dev))"
    ),
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS log (id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER, key TEXT, dev TEXT, ip TEXT, ok INTEGER, reason TEXT)"
    ),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS fails (ip TEXT PRIMARY KEY, n INTEGER NOT NULL, t INTEGER NOT NULL)"),
    // uma linha por "vez que o app ficou aberto/rodando": comeca no 1o ping e estica a cada ping
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS sessions (id INTEGER PRIMARY KEY AUTOINCREMENT, key TEXT NOT NULL, dev TEXT NOT NULL, start INTEGER NOT NULL, last INTEGER NOT NULL, fg INTEGER NOT NULL DEFAULT 0, app TEXT, ip TEXT, country TEXT, st TEXT, pings INTEGER NOT NULL DEFAULT 1)"
    ),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS sessions_last ON sessions (last)"),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS sessions_kd ON sessions (key, dev, last)"),
    // o que a pessoa fez no app (bypass e modos), com horario
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS events (id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER NOT NULL, key TEXT NOT NULL, dev TEXT NOT NULL, kind TEXT NOT NULL, detail TEXT)"
    ),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS events_t ON events (t)"),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS log_t ON log (t)"),
    // suporte: conversa da pessoa com a staff (de = 'user' ou 'staff'; lida = a outra ponta já viu)
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS msgs (id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER NOT NULL, key TEXT NOT NULL, dev TEXT NOT NULL, de TEXT NOT NULL, autor TEXT, texto TEXT NOT NULL, lida INTEGER NOT NULL DEFAULT 0)"
    ),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS msgs_kd ON msgs (key, dev, id)"),
    // resultado do "testar meu app"
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS diags (id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER NOT NULL, key TEXT NOT NULL, dev TEXT NOT NULL, app TEXT, dados TEXT)"
    ),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS diags_kd ON diags (key, dev, id)"),
    // eventos e campeonatos
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS eventos (id INTEGER PRIMARY KEY AUTOINCREMENT, nome TEXT NOT NULL, quando INTEGER NOT NULL, valor TEXT, vagas INTEGER NOT NULL DEFAULT 0, info TEXT, criado INTEGER NOT NULL)"
    ),
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS inscritos (evento INTEGER NOT NULL, key TEXT NOT NULL, dev TEXT NOT NULL, apelido TEXT, t INTEGER NOT NULL, PRIMARY KEY (evento, key, dev))"
    ),
    // amigos: perfil por aparelho (só existe se a pessoa ligar), pedidos/amizades e o "bora jogar?"
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS perfis (key TEXT NOT NULL, dev TEXT NOT NULL, codigo TEXT NOT NULL UNIQUE, apelido TEXT NOT NULL, ligado INTEGER NOT NULL DEFAULT 1, ativ TEXT, visto INTEGER, conq TEXT, PRIMARY KEY (key, dev))"
    ),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS amizades (a TEXT NOT NULL, b TEXT NOT NULL, ok INTEGER NOT NULL DEFAULT 0, t INTEGER NOT NULL, PRIMARY KEY (a, b))"),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS amizades_b ON amizades (b)"),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS toques (id INTEGER PRIMARY KEY AUTOINCREMENT, para TEXT NOT NULL, de TEXT NOT NULL, t INTEGER NOT NULL)"),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS toques_para ON toques (para)"),
    // rank: números de cada aparelho por mês ("2026-11") e o total ("geral")
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS rank (key TEXT NOT NULL, dev TEXT NOT NULL, per TEXT NOT NULL, apelido TEXT NOT NULL, vit INTEGER NOT NULL DEFAULT 0, der INTEGER NOT NULL DEFAULT 0, valor REAL NOT NULL DEFAULT 0, byp INTEGER NOT NULL DEFAULT 0, seq INTEGER NOT NULL DEFAULT 0, t INTEGER NOT NULL, PRIMARY KEY (key, dev, per))"
    ),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS rank_per ON rank (per, vit)"),
    // loja: pedidos com comprovante do pix, plano VIP e revendedores
    env.DB.prepare(
      "CREATE TABLE IF NOT EXISTS pedidos (id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER NOT NULL, key TEXT NOT NULL, dev TEXT NOT NULL, plano TEXT NOT NULL, nome TEXT, dias INTEGER NOT NULL, preco REAL NOT NULL, vip INTEGER NOT NULL DEFAULT 0, img TEXT, status TEXT NOT NULL DEFAULT 'novo', por TEXT, t2 INTEGER, motivo TEXT)"
    ),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS pedidos_st ON pedidos (status, id)"),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS vip (key TEXT PRIMARY KEY, ate INTEGER NOT NULL)"),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS revenda (key TEXT PRIMARY KEY, nome TEXT NOT NULL, creditos INTEGER NOT NULL DEFAULT 0, vendidas INTEGER NOT NULL DEFAULT 0, t INTEGER NOT NULL)"),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS revenda_keys (k TEXT PRIMARY KEY, rev TEXT NOT NULL, dias INTEGER NOT NULL, label TEXT, t INTEGER NOT NULL)"),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS revenda_keys_rev ON revenda_keys (rev, t)"),
    // galeria de temas da comunidade e sorteio ao vivo
    env.DB.prepare("CREATE TABLE IF NOT EXISTS galeria (id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER NOT NULL, key TEXT NOT NULL, apelido TEXT, nome TEXT NOT NULL, visual TEXT NOT NULL, curtidas INTEGER NOT NULL DEFAULT 0, oculto INTEGER NOT NULL DEFAULT 0)"),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS galeria_curtida (gid INTEGER NOT NULL, key TEXT NOT NULL, PRIMARY KEY (gid, key))"),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS sorteio (id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER NOT NULL, premio TEXT NOT NULL, dias INTEGER NOT NULL DEFAULT 0, fim INTEGER NOT NULL, status TEXT NOT NULL DEFAULT 'aberto', girado_em INTEGER, vencedor TEXT, venc_key TEXT, por TEXT)"),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS sorteio_part (sid INTEGER NOT NULL, key TEXT NOT NULL, dev TEXT NOT NULL, apelido TEXT NOT NULL, t INTEGER NOT NULL, PRIMARY KEY (sid, key))"),
  ]);
  // migração: colunas novas de specs do aparelho (ADD COLUMN dá erro se já existe, então ignora)
  const colunasNovas = [
    "tela TEXT", "ram INTEGER", "armaz INTEGER", "emu INTEGER",
    "patch TEXT", "fuso TEXT", "cpu TEXT", "root INTEGER",
  ];
  for (const col of colunasNovas) {
    try { await env.DB.prepare("ALTER TABLE devices ADD COLUMN " + col).run(); } catch (e) { /* já existe */ }
  }
  // rank: tempo de app (minutos) e a frase do perfil do dono
  for (const col of ["uso INTEGER NOT NULL DEFAULT 0", "frase TEXT", "jog REAL NOT NULL DEFAULT 0", "salas INTEGER NOT NULL DEFAULT 0", "vals TEXT", "estilo TEXT"]) {
    try { await env.DB.prepare("ALTER TABLE rank ADD COLUMN " + col).run(); } catch (e) { /* já existe */ }
  }
  ready = true;
}

async function tooMany(env, ip, now) {
  const r = await env.DB.prepare("SELECT n, t FROM fails WHERE ip = ?").bind(ip).first();
  return !!(r && now - r.t < WINDOW && r.n >= MAX_FAILS);
}

async function addFail(env, ip, now) {
  await env.DB.prepare(
    "INSERT INTO fails (ip, n, t) VALUES (?1, 1, ?2) ON CONFLICT(ip) DO UPDATE SET n = CASE WHEN ?2 - t > ?3 THEN 1 ELSE n + 1 END, t = ?2"
  )
    .bind(ip, now, WINDOW)
    .run();
}

async function addLog(env, now, key, dev, ip, ok, reason) {
  await env.DB.prepare("INSERT INTO log (t, key, dev, ip, ok, reason) VALUES (?, ?, ?, ?, ?, ?)")
    .bind(now, key, dev, ip, ok ? 1 : 0, reason)
    .run();
}

// ---------------------------------------------------------------- assinatura
async function sign(env, payload) {
  if (!signKeyCache) {
    signKeyCache = await crypto.subtle.importKey(
      "jwk",
      JSON.parse(env.SIGN_KEY),
      { name: "ECDSA", namedCurve: "P-256" },
      false,
      ["sign"]
    );
  }
  const sig = await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, signKeyCache, ENC.encode(payload));
  return b64(sig); // 64 bytes (r||s)
}

// ---------------------------------------------------------------- /v1/auth (o app)
// certificado da chave oficial de assinatura do app (público: está dentro de todo APK)
const CERT_OFICIAL = "6f4823b70f17c5855bd88616143663df26250243dec6660bcb3ce846385fdedf";

async function authRoute(req, env, ip, country) {
  let b;
  try {
    b = await req.json();
  } catch (e) {
    return json({ ok: false, reason: "bad" }, 400);
  }
  const now = Date.now();
  if (await tooMany(env, ip, now)) return json({ ok: false, reason: "limit" }, 429);

  const key = normKey(b.key);
  const dev = clean(b.dev, 128).toLowerCase();
  const nonce = clean(b.nonce, 64);
  if (!/^[A-Z0-9-]{4,64}$/.test(key) || !/^[a-f0-9]{16,128}$/.test(dev) || !/^[A-Za-z0-9_-]{8,64}$/.test(nonce)) {
    await addFail(env, ip, now);
    return json({ ok: false, reason: "invalid" });
  }

  const isOwner = await ehDono(env, key);
  const rec = isOwner
    ? OWNER_REC
    : await env.DB.prepare("SELECT key, role, label, exp, max_dev, revoked FROM keys WHERE key = ?").bind(key).first();

  if (!rec) {
    await addFail(env, ip, now);
    await addLog(env, now, "?", dev.slice(0, 12), ip, false, "invalid");
    return json({ ok: false, reason: "invalid" });
  }

  const deny = async (reason) => {
    await addLog(env, now, rec.key, dev.slice(0, 12), ip, false, reason);
    return json({ ok: false, reason: reason });
  };

  if (rec.revoked) return deny("revoked");
  if (rec.exp && rec.exp < now) return deny("expired");
  if (rec.role !== "owner" && (await emManutencao(env))) return deny("manutencao");
  // proteção contra app pirata: o app novo manda o certificado de quem assinou o APK. Diferente do oficial = APK mexido.
  // App antigo não manda nada (passa como antes). "erro" = o Android não deixou ler (passa).
  const cs = clean(b.cs, 80).toLowerCase();
  if (cs && cs !== "erro" && cs !== CERT_OFICIAL) return deny("pirata");

  const brand = clean(b.brand, 40);
  const model = clean(b.model, 60);
  const android = clean(b.android, 20);
  const sdk = clamp(toInt(b.sdk, 0), 0, 99);
  const app = clean(b.app, 20);
  const lang = clean(b.lang, 20);
  const tela = clean(b.tela, 24);
  const ram = Math.max(0, toInt(b.ram, 0));
  const armaz = Math.max(0, toInt(b.armaz, 0));
  const emu = b.emu ? 1 : 0;
  const patch = clean(b.patch, 16);
  const fuso = clean(b.fuso, 48);
  const cpu = clean(b.cpu, 40);
  const root = b.root ? 1 : 0;

  const row = await env.DB.prepare("SELECT blocked FROM devices WHERE key = ? AND dev = ?").bind(rec.key, dev).first();
  if (row) {
    if (row.blocked) return deny("blocked");
    try {
      await env.DB.prepare(
        "UPDATE devices SET last_seen = ?, n = n + 1, ip = ?, country = ?, brand = ?, model = ?, android = ?, sdk = ?, app = ?, lang = ?, tela = ?, ram = ?, armaz = ?, emu = ?, patch = ?, fuso = ?, cpu = ?, root = ? WHERE key = ? AND dev = ?"
      )
        .bind(now, ip, country, brand, model, android, sdk, app, lang, tela, ram, armaz, emu, patch, fuso, cpu, root, rec.key, dev)
        .run();
    } catch (e) {
      // blindagem: se as colunas novas ainda nao existirem, grava so o basico (login nunca quebra)
      await env.DB.prepare(
        "UPDATE devices SET last_seen = ?, n = n + 1, ip = ?, country = ?, brand = ?, model = ?, android = ?, sdk = ?, app = ?, lang = ? WHERE key = ? AND dev = ?"
      )
        .bind(now, ip, country, brand, model, android, sdk, app, lang, rec.key, dev)
        .run();
    }
  } else {
    const c = await env.DB.prepare("SELECT COUNT(*) AS n FROM devices WHERE key = ?").bind(rec.key).first();
    if (c && c.n >= rec.max_dev) return deny("device_limit");
    try {
      await env.DB.prepare(
        "INSERT INTO devices (key, dev, brand, model, android, sdk, app, lang, tela, ram, armaz, emu, patch, fuso, cpu, root, ip, country, first_seen, last_seen, n, blocked) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)"
      )
        .bind(rec.key, dev, brand, model, android, sdk, app, lang, tela, ram, armaz, emu, patch, fuso, cpu, root, ip, country, now, now)
        .run();
    } catch (e) {
      await env.DB.prepare(
        "INSERT INTO devices (key, dev, brand, model, android, sdk, app, lang, ip, country, first_seen, last_seen, n, blocked) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0)"
      )
        .bind(rec.key, dev, brand, model, android, sdk, app, lang, ip, country, now, now)
        .run();
    }
  }
  // "renew" = o app so reconfirmou a key sozinho (a cada 6 h); "ok" = a pessoa entrou com a key
  await addLog(env, now, rec.key, dev.slice(0, 12), ip, true, b.modo === "renovar" ? "renew" : "ok");

  const exp = rec.exp || 0;
  const kh = (await sha256hex(key)).slice(0, 16);
  const payload = ["NOCRY1", dev, kh, rec.role, exp, now, nonce].join("|");
  return json({ ok: true, role: rec.role, label: rec.label || "", exp: exp, ts: now, p: payload, sig: await sign(env, payload) });
}

// ---------------------------------------------------------------- /v1/ping (o app avisa que esta em uso)
// Corpo: { key, dev, app, fg, agora, estado: {...}, ev: [{i, t, k, d}] }
// Atualiza "visto por ultimo", abre/estica a sessao e grava os eventos que vieram juntos.
async function pingRoute(req, env, ip, country) {
  let b;
  try {
    b = await req.json();
  } catch (e) {
    return json({ ok: false, reason: "bad" }, 400);
  }
  const now = Date.now();
  if (await tooMany(env, ip, now)) return json({ ok: false, reason: "limit" }, 429);

  const key = normKey(b.key);
  const dev = clean(b.dev, 128).toLowerCase();
  if (!/^[A-Z0-9-]{4,64}$/.test(key) || !/^[a-f0-9]{16,128}$/.test(dev)) {
    await addFail(env, ip, now);
    return json({ ok: false, reason: "invalid" });
  }
  const isOwner = await ehDono(env, key);
  const rec = isOwner
    ? OWNER_REC
    : await env.DB.prepare("SELECT key, role, exp, revoked FROM keys WHERE key = ?").bind(key).first();
  if (!rec) {
    await addFail(env, ip, now);
    return json({ ok: false, reason: "invalid" });
  }
  if (rec.revoked) return json({ ok: false, reason: "revoked" });
  if (rec.exp && rec.exp < now) return json({ ok: false, reason: "expired" });
  // so vale pra aparelho que ja entrou com essa key
  const d = await env.DB.prepare("SELECT blocked FROM devices WHERE key = ? AND dev = ?").bind(rec.key, dev).first();
  if (!d) return json({ ok: false, reason: "invalid" });
  if (d.blocked) return json({ ok: false, reason: "blocked" });

  const app = clean(b.app, 20);
  const fg = b.fg ? 1 : 0;
  const st = clean(JSON.stringify(b.estado && typeof b.estado === "object" ? b.estado : {}), 600);

  const ops = [
    env.DB.prepare("UPDATE devices SET last_seen = ?, ip = ?, country = ?, app = ? WHERE key = ? AND dev = ?").bind(
      now, ip, country, app, rec.key, dev
    ),
  ];
  const s = await env.DB.prepare("SELECT id, last FROM sessions WHERE key = ? AND dev = ? ORDER BY last DESC LIMIT 1")
    .bind(rec.key, dev)
    .first();
  if (s && now - s.last < SESSION_GAP) {
    ops.push(
      env.DB.prepare("UPDATE sessions SET last = ?, fg = ?, app = ?, ip = ?, country = ?, st = ?, pings = pings + 1 WHERE id = ?").bind(
        now, fg, app, ip, country, st, s.id
      )
    );
  } else {
    ops.push(
      env.DB.prepare(
        "INSERT INTO sessions (key, dev, start, last, fg, app, ip, country, st, pings) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1)"
      ).bind(rec.key, dev, now, now, fg, app, ip, country, st)
    );
  }

  // eventos: o horario vem do celular; corrige pelo relogio do servidor (o celular pode estar adiantado/atrasado)
  const agoraCel = toInt(b.agora, now);
  const ev = Array.isArray(b.ev) ? b.ev.slice(0, 60) : [];
  for (const e of ev) {
    if (!e || KINDS.indexOf(e.k) < 0) continue;
    const atras = clamp(agoraCel - toInt(e.t, agoraCel), 0, 7 * DAY);
    ops.push(
      env.DB.prepare("INSERT INTO events (t, key, dev, kind, detail) VALUES (?, ?, ?, ?, ?)").bind(
        now - atras, rec.key, dev, e.k, clean(e.d, 120)
      )
    );
  }
  await env.DB.batch(ops);
  const resp = { ok: true, ts: now, manutencao: !isOwner && (await emManutencao(env)), manut_em: await manutMarcada(env) };
  // extras (versões novas do app): aviso do dono, resposta da staff, eventos novos e "bora jogar?" dos amigos
  try {
    resp.aviso = await avisoAtual(env);
    const g = await globaisPing(env, now);
    resp.evmax = g.evmax;
    // tudo que é da pessoa numa leitura só (antes eram 4 idas ao banco)
    const u = await env.DB.prepare(
      "SELECT (SELECT COUNT(*) FROM msgs WHERE key = ?1 AND dev = ?2 AND de = 'staff' AND lida = 0) AS sup, " +
      "(SELECT ate FROM vip WHERE key = ?1) AS vip, " +
      "(SELECT codigo FROM perfis WHERE key = ?1 AND dev = ?2 AND ligado = 1) AS pf, " +
      "(SELECT 1 FROM sorteio_part WHERE sid = ?3 AND key = ?1) AS eu"
    ).bind(rec.key, dev, g.sorteio ? g.sorteio.id : 0).first();
    resp.sup = u ? u.sup : 0;
    resp.vip_ate = u && u.vip ? u.vip : 0;
    if (g.sorteio) {
      const so = g.sorteio;
      resp.sorteio = { id: so.id, premio: so.premio, dias: so.dias, fim: so.fim, status: so.status, girado_em: so.girado_em || 0, vencedor: so.vencedor || "",
        ganhei: !!(so.venc_key && so.venc_key === rec.key), n: so.n, eu: !!(u && u.eu) };
    }
    const pf = u && u.pf ? { codigo: u.pf } : null;
    if (pf) {
      const ativ = clean(b.ativ, 20);
      await env.DB.prepare("UPDATE perfis SET visto = ?, ativ = ? WHERE key = ? AND dev = ?").bind(now, ativ, rec.key, dev).run();
      const tq = (await env.DB.prepare("SELECT id, de, t FROM toques WHERE para = ? ORDER BY id LIMIT 10").bind(pf.codigo).all()).results;
      if (tq.length) {
        await env.DB.prepare("DELETE FROM toques WHERE para = ? AND id <= ?").bind(pf.codigo, tq[tq.length - 1].id).run();
        resp.toques = tq.filter(function (x) { return now - x.t < 30 * 60000; }).map(function (x) { return x.de; });
      }
    }
  } catch (e) { /* tabela nova ainda criando: ignora nesta volta */ }
  return json(resp);
}

// ---------------------------------------------------------------- extras do app (suporte, eventos, amigos)
async function extrasRoute(req, env, ip) {
  let b;
  try {
    b = await req.json();
  } catch (e) {
    return json({ ok: false, reason: "bad" }, 400);
  }
  const now = Date.now();
  // key de dono: confere o limite de erros e a key AO MESMO TEMPO (cada ida ao banco atrasava a IA e a voz).
  // As outras keys continuam do jeito de antes (um depois do outro) até o dono mandar lançar pra todo mundo.
  const pareceDono = ownerKey(env) !== "" && normKey(b.key) === ownerKey(env);
  let a;
  if (pareceDono) {
    const [muitos, aa] = await Promise.all([tooMany(env, ip, now), appAuth(env, b, ip, now)]);
    if (muitos) return json({ ok: false, reason: "limit" }, 429);
    a = aa;
  } else {
    if (await tooMany(env, ip, now)) return json({ ok: false, reason: "limit" }, 429);
    a = await appAuth(env, b, ip, now);
  }
  if (a.erro) return a.erro;
  const key = a.rec.key, dev = a.dev, op = String(b.op || "");

  // ---- suporte
  if (op === "sup_ler") {
    const rows = (await env.DB.prepare("SELECT id, t, de, autor, texto FROM msgs WHERE key = ? AND dev = ? ORDER BY id DESC LIMIT 60").bind(key, dev).all()).results;
    await env.DB.prepare("UPDATE msgs SET lida = 1 WHERE key = ? AND dev = ? AND de = 'staff' AND lida = 0").bind(key, dev).run();
    return json({ ok: true, msgs: rows.reverse() });
  }
  if (op === "sup_enviar") {
    const texto = clean(b.texto, 600).trim();
    if (!texto) return json({ ok: false, reason: "vazio" });
    const hoje = await env.DB.prepare("SELECT COUNT(*) n FROM msgs WHERE key = ? AND dev = ? AND de = 'user' AND t > ?").bind(key, dev, now - 86400000).first();
    if (hoje && hoje.n >= 40) return json({ ok: false, reason: "muitas" });
    await env.DB.prepare("INSERT INTO msgs (t, key, dev, de, autor, texto) VALUES (?, ?, ?, 'user', '', ?)").bind(now, key, dev, texto).run();
    // atendente automático: a IA responde primeiro (em segundo plano); a mensagem continua "nova" pra staff no painel
    const auto = atendenteAuto(env, key, dev, texto, now).catch((e) => console.log("atendente: " + ((e && e.message) || e)));
    if (CTX && CTX.waitUntil) CTX.waitUntil(auto); else await auto;
    return json({ ok: true });
  }
  if (op === "diag") {
    const dados = clean(JSON.stringify(b.dados && typeof b.dados === "object" ? b.dados : {}), 4000);
    await env.DB.batch([
      env.DB.prepare("INSERT INTO diags (t, key, dev, app, dados) VALUES (?, ?, ?, ?, ?)").bind(now, key, dev, clean(b.app, 20), dados),
      env.DB.prepare("DELETE FROM diags WHERE key = ? AND dev = ? AND id NOT IN (SELECT id FROM diags WHERE key = ? AND dev = ? ORDER BY id DESC LIMIT 5)").bind(key, dev, key, dev),
    ]);
    return json({ ok: true });
  }

  // ---- IA do NOCRY: entende o pedido e devolve as ações. Quem faz é o app, e só ações da lista fechada.
  // A chave da IA fica SÓ no segredo ANTHROPIC_API_KEY deste Worker (nunca no app nem no repositório).
  if (op === "ia") {
    // sem chave paga: usa a IA grátis do próprio Cloudflare (Workers AI, cota grátis todo dia)
    if (!env.ANTHROPIC_API_KEY && !env.GEMINI_API_KEY && !env.GROQ_API_KEY && !env.AI) return json({ ok: false, reason: "sem_ia" });
    const texto = clean(b.texto, 800).trim();
    if (!texto) return json({ ok: false, reason: "vazio" });
    const dia = new Date(now).toISOString().slice(0, 10);
    if (!iaTabelaOk) {
      await env.DB.prepare("CREATE TABLE IF NOT EXISTS ia_uso (key TEXT NOT NULL, dia TEXT NOT NULL, n INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (key, dia))").run();
      iaTabelaOk = true;
    }
    // dono: o limite do dia é conferido enquanto a IA já está pensando (não espera mais uma ida ao banco antes de começar)
    const usoIaP = env.DB.prepare("SELECT n FROM ia_uso WHERE key = ? AND dia = ?").bind(key, dia).first().catch(() => null);
    const limite = a.rec.role === "owner" ? 400 : Number(env.IA_LIMITE_DIA || 40) * ((await vipAte(env, a.rec.key)) > now ? 2 : 1);
    if (!a.owner) {
      const uso0 = await usoIaP;
      if (uso0 && uso0.n >= limite) return json({ ok: false, reason: "ia_limite" });
    }
    // a contagem é gravada enquanto a IA já está pensando (não faz a pessoa esperar mais uma ida ao banco)
    const gravaIa = env.DB.prepare("INSERT INTO ia_uso (key, dia, n) VALUES (?, ?, 1) ON CONFLICT (key, dia) DO UPDATE SET n = n + 1").bind(key, dia).run().catch(() => {});
    if (CTX && CTX.waitUntil) CTX.waitUntil(gravaIa); else await gravaIa;

    const acoes = b.acoes && typeof b.acoes === "object" ? b.acoes : {};
    const nomes = Object.keys(acoes).filter((k) => /^[a-z_]{2,32}$/.test(k)).slice(0, 60);
    const lista = nomes.map((k) => "- " + k + ": " + clean(acoes[k], 420)).join("\n");
    const estado = clean(JSON.stringify(b.estado && typeof b.estado === "object" ? b.estado : {}), 3500);
    const sistema =
      "Você é a assistente pessoal do app NOCRY, no estilo do Jarvis do Homem de Ferro: inteligente, rápida, simpática e direta, falando português do Brasil simples. " +
      "Você conversa sobre qualquer assunto, responde perguntas gerais, dá dicas de Free Fire, explica os erros do app, olha imagens que mandarem e, quando a pessoa pedir algo que dá pra fazer no celular, escolhe ações da lista.\n" +
      'Responda SÓ com um JSON assim: {"resposta": "texto", "passos": [{"acao": "nome", "min": 0, "arg": ""}]}\n' +
      "Regras:\n" +
      "- Só use ações da lista, e só quando a pessoa pedir pra fazer algo. min = daqui a quantos minutos (0 = agora). \"por 30 minutos\" = liga agora e desliga com min 30. Horário (ex.: às 22h) = calcule os minutos a partir da hora atual.\n" +
      "- Free Fire MAX = jogo_abrir com arg max; Free Fire normal = arg normal.\n" +
      "- Perguntas e conversa: responda de verdade, curto e útil, sem ações. Se for algo atual que você não sabe (notícias, preços, resultados), diga que não tem internet em tempo real e ofereça pesquisar (ação pesquisar).\n" +
      "- Erros do app: só fale de erros ou rode \"verificar\" quando o usuário PERGUNTAR de erro/problema ou pedir pra verificar/arrumar. Nunca diga que o serviço de voz está com erro. Quando ele perguntar, explique simples usando o estado e o log; se uma ação ajudar (verificar, adb_ligar, instalar_pastas), inclua.\n" +
      "- resposta curta (até 4 frases), boa pra ser lida em voz alta, sem markdown e sem listas. Não repita a lista do que vai fazer: o app mostra cada ação feita.\n" +
      "- Nunca invente ações. Nunca peça token, senha, pix ou dados pessoais.\n" +
      "- Entenda o que a pessoa quer de verdade, mesmo falando solto ou com gíria. Se ela só comentar algo (ex.: \"vou te mandar uma foto\"), responda natural e curto (ex.: \"Beleza, manda aí pelo botão de imagem\"). NUNCA devolva a resposta vazia sem ações: sempre diga alguma coisa.\n" +
      "- Mensagem curta como \"?\", \"e aí?\", \"continua\" depois de um pedido: continue ou refaça o pedido anterior da conversa, não responda só ao \"?\".\n" +
      "- Bypass: no arg de bypass_ligar e bypass_aplicar só ponha o tipo (completo, normal, simples) e o gatilho (dnd, bt, carga, volume) que a pessoa DISSE. Se ela não disse, deixe o arg vazio: o app pergunta o que faltou. Nunca escolha por ela.\n" +
      "- Palavra-chave: se a pessoa pedir pra criar uma (ex.: \"quando eu falar bora jogar, abre o free fire e liga o bypass completo\"), use palavra_criar com arg \"bora jogar|abre o free fire e liga o bypass completo\" (a palavra, uma barra, e o que fazer, do jeito que ela pediria). Pra apagar use palavra_remover, pra listar use palavra_listar.\n" +
      "- Se faltar uma informação importante pra fazer o que ela pediu e o app não pergunta sozinho, pergunte em uma frase curta em vez de adivinhar.\n" +
      "Quem te criou: o Aucerola, criador e dono do NOCRY. Foi ele que desenvolveu o app e você. Sempre que perguntarem quem te criou, quem fez ou desenvolveu o app, quem é o dono, ou a história do app, diga isso com orgulho e conte a história abaixo com as suas palavras (sem inventar datas, números ou detalhes que não estão aqui; se perguntarem algo que não está aqui, diga que isso só o Aucerola sabe contar).\n" +
      "História do NOCRY: " + (env.IA_HISTORIA ||
        "O NOCRY nasceu da ideia do Aucerola de ajudar os jogadores de Free Fire a jogar melhor e com menos trabalho. Começou com a conexão pelo ADB e o bypass. Depois vieram a otimização que deixa o jogo mais liso, o modo competitivo (toque rápido), a instalação das pastas, o bot de fila que entra nas salas sozinho, o caderninho das apostas, o rank, os eventos e os temas do Estúdio. Por último o Aucerola criou você, a IA do app, pra conversar por voz, ver imagens e fazer as coisas no celular pela pessoa. Tudo que sai de novo é testado primeiro pelo Aucerola na key de dono antes de chegar pra todo mundo.") + "\n" +
      "Ações:\n" + lista;

    // conversa: tem que começar com "user" e alternar
    const msgs = [];
    for (const m of (Array.isArray(b.hist) ? b.hist : []).slice(-6)) {
      if (!m || (m.role !== "user" && m.role !== "assistant")) continue;
      const c = clean(m.content, 600) || ".";
      if (msgs.length && msgs[msgs.length - 1].role === m.role) msgs[msgs.length - 1].content += "\n" + c;
      else if (msgs.length || m.role === "user") msgs.push({ role: m.role, content: c });
    }
    const img = typeof b.imagem === "string" && b.imagem.length > 100 && b.imagem.length < 2000000 && /^[A-Za-z0-9+/=]+$/.test(b.imagem) ? b.imagem : "";
    const agoraBR = new Date(now - 3 * 3600000).toISOString().slice(11, 16);
    const final = "Hora atual (Brasília): " + agoraBR + "\nEstado do app agora: " + estado + "\n\nPedido: " + texto;
    if (msgs.length && msgs[msgs.length - 1].role === "user") msgs[msgs.length - 1].content += "\n" + final;
    else msgs.push({ role: "user", content: final });

    // cérebros em fila: o primeiro que responder ganha. Se um cansar (cota do dia, fora do ar, demorou), passa pro próximo.
    // O app espera até 30 s: a fila toda tem 26 s.
    const prazo = Date.now() + 26000;
    let txt = "", fonte = "";
    // os que foram pulados e por quê: vai junto do nome de quem respondeu, pra aparecer no log do app
    const pulos = [];
    // dono: um serviço sem cota do DIA fica 1 hora de lado (não perde tempo tentando a cada pedido)
    const parado = (n) => descansando(n) || (a.owner && semCotaHoje(n));
    const tentar = async (nome, max, fn) => {
      if (txt) return;
      if (parado(nome)) { pulos.push(nome + " descansando (" + (motivoFrio[nome] || "?") + ")"); return; }
      const ms = Math.min(max, prazo - Date.now());
      if (ms < 2500) return;
      const t0 = Date.now();
      delete motivoFrio[nome];
      try {
        const r = await fn(ms);
        if (typeof r === "string" && r.trim()) { txt = r; fonte = nome; }
        else pulos.push(nome + " " + (motivoFrio[nome] || "veio vazio") + " em " + (Date.now() - t0) + "ms");
        console.log("ia " + nome + ": " + (txt ? "respondeu" : "sem resposta") + " em " + (Date.now() - t0) + " ms");
      } catch (e) {
        const demorou = e && (e.name === "AbortError" || e.message === "demorou");
        descansa(nome, demorou ? 20000 : 30000);
        motivoFrio[nome] = demorou ? "demorou demais" : "erro " + ((e && e.message) || String(e)).slice(0, 60);
        pulos.push(nome + " " + motivoFrio[nome]);
        console.log("ia " + nome + ": " + motivoFrio[nome]);
      }
    };
    // dois ao mesmo tempo: começa o primeiro; se ele não responder em [atraso] ms (ou falhar), o próximo começa junto.
    // Quem responder primeiro ganha (o Gemini principal é mais esperto, mas às vezes fica lento ou lotado)
    const tentarJuntos = (lista, atraso) => new Promise((resolve) => {
      if (txt) return resolve();
      const vivos = lista.filter((x) => {
        if (parado(x[0])) { pulos.push(x[0] + " descansando (" + (motivoFrio[x[0]] || "?") + ")"); return false; }
        return true;
      });
      let i = 0, pendentes = 0, acabou = false, timer = null;
      const rodando = new Set();
      const fim = () => {
        if (acabou) return;
        acabou = true;
        clearTimeout(timer);
        for (const n of rodando) pulos.push(n + " ainda pensando");
        resolve();
      };
      const proximo = () => {
        if (acabou) return;
        if (i >= vivos.length) { if (!pendentes) fim(); return; }
        const [nome, max, fn] = vivos[i++];
        const ms = Math.min(max, prazo - Date.now());
        if (ms < 2500) { proximo(); return; }
        pendentes++;
        rodando.add(nome);
        const t0 = Date.now();
        delete motivoFrio[nome];
        Promise.resolve().then(() => fn(ms)).then((r) => {
          if (acabou) return;
          if (typeof r === "string" && r.trim()) { rodando.delete(nome); txt = r; fonte = nome; fim(); }
          else pulos.push(nome + " " + (motivoFrio[nome] || "veio vazio") + " em " + (Date.now() - t0) + "ms");
        }, (e) => {
          const demorou = e && (e.name === "AbortError" || e.message === "demorou");
          descansa(nome, demorou ? 20000 : 30000);
          motivoFrio[nome] = demorou ? "demorou demais" : "erro " + ((e && e.message) || String(e)).slice(0, 60);
          if (!acabou) pulos.push(nome + " " + motivoFrio[nome]);
        }).finally(() => {
          pendentes--;
          rodando.delete(nome);
          if (acabou) return;
          clearTimeout(timer);
          if (i < vivos.length) proximo(); else if (!pendentes) fim();
        });
        if (i < vivos.length) { clearTimeout(timer); timer = setTimeout(proximo, atraso); }
      };
      proximo();
    });
    if (env.ANTHROPIC_API_KEY) await tentar("claude", 20000, (ms) => pensarClaude(env, sistema, msgs, img, ms));
    // o Groq (bem rápido) também entra na disputa quando não tem imagem: se o Gemini não responder em 1,5 s, o próximo começa junto
    if (env.GEMINI_API_KEY) await tentarJuntos([
      ["gemini", 12000, (ms) => pensarGemini(env, "gemini", env.IA_MODELO_GEMINI || "gemini-flash-latest", sistema, msgs, img, ms)],
      ["gemini-lite", 12000, (ms) => pensarGemini(env, "gemini-lite", env.IA_MODELO_GEMINI_LITE || "gemini-flash-lite-latest", sistema, msgs, img, ms)],
    ].concat(a.owner && env.GROQ_API_KEY && !img ? [["groq", 10000, (ms) => pensarGroq(env, "groq", env.IA_MODELO_GROQ || "openai/gpt-oss-120b", sistema, msgs, ms)]] : []), a.owner ? 1500 : 3000);
    if (env.GROQ_API_KEY && !img) {
      await tentar("groq", 10000, (ms) => pensarGroq(env, "groq", env.IA_MODELO_GROQ || "openai/gpt-oss-120b", sistema, msgs, ms));
      await tentar("groq-leve", 8000, (ms) => pensarGroq(env, "groq-leve", env.IA_MODELO_GROQ_LEVE || "openai/gpt-oss-20b", sistema, msgs, ms));
    }
    if (env.AI) await tentar("cloudflare", 26000, (ms) => pensarCloudflare(env, sistema, msgs, img, ms));
    const usoIa = await usoIaP;
    if (usoIa && usoIa.n >= limite) return json({ ok: false, reason: "ia_limite" });
    if (!txt) return json({ ok: false, reason: "ia_erro" });
    if (pulos.length) fonte += " · pulou: " + pulos.join("; ").slice(0, 300);
    let o = null;
    try {
      const i = txt.indexOf("{"), j = txt.lastIndexOf("}");
      if (i >= 0 && j > i) o = JSON.parse(txt.slice(i, j + 1));
    } catch (e) {}
    if (!o) return json({ ok: true, resposta: clean(txt, 1200), passos: [], fonte });
    const passos = (Array.isArray(o.passos) ? o.passos : []).slice(0, 12)
      .filter((p) => p && nomes.includes(String(p.acao)))
      .map((p) => ({ acao: String(p.acao), min: Math.max(0, Math.min(1440, Number(p.min) || 0)), arg: clean(p.arg, 220) }));
    return json({ ok: true, resposta: clean(o.resposta, 1200), passos, fonte });
  }

  // ---- ouvido da IA: o app grava só o pedaço em que a pessoa falou (WAV 16 kHz) e o Whisper do Cloudflare escreve o texto.
  // O áudio não é guardado em lugar nenhum e o texto só volta pro app; aqui só se conta quantos segundos cada key usou no dia.
  if (op === "ouvir") {
    if (!env.AI && !env.GROQ_API_KEY) return json({ ok: false, reason: "sem_ia" });
    const audio = typeof b.audio === "string" ? b.audio : "";
    // WAV de verdade ("RIFF" em base64 = "UklGR") e no máximo uns 25 s (16 kHz, 16 bits, mono = 32 000 bytes por segundo)
    if (audio.length < 2000 || audio.length > 1200000 || !audio.startsWith("UklGR")) return json({ ok: false, reason: "audio_invalido" });
    const bytes = Math.floor(audio.length * 3 / 4) - (audio.endsWith("==") ? 2 : audio.endsWith("=") ? 1 : 0);
    const seg = Math.max(0.5, Math.min(30, (bytes - 44) / 32000));
    const dia = new Date(now).toISOString().slice(0, 10);
    if (!sttTabelaOk) {
      await env.DB.prepare("CREATE TABLE IF NOT EXISTS stt_uso (key TEXT NOT NULL, dia TEXT NOT NULL, seg REAL NOT NULL DEFAULT 0, PRIMARY KEY (key, dia))").run();
      sttTabelaOk = true;
    }
    const limite = a.rec.role === "owner" ? Number(env.STT_LIMITE_DONO || 3600) : Number(env.STT_LIMITE_DIA || 300);
    const dica = clean(b.dica, 200).trim();
    const entrada = { audio: audio, language: "pt", beam_size: 2 };
    if (dica) entrada.initial_prompt = dica;
    // confere o limite do dia ao mesmo tempo que o Whisper trabalha (um não espera o outro)
    const usoP = env.DB.prepare("SELECT seg FROM stt_uso WHERE key = ? AND dia = ?").bind(key, dia).first().catch(() => null);
    // 1º o Groq (grátis e bem rápido); se ele cansar ou falhar, o Whisper do próprio Cloudflare
    let escrito = null, fonte = "";
    if (env.GROQ_API_KEY && !descansando("groq-voz")) {
      const t0 = Date.now();
      try {
        escrito = await ouvirGroq(env, audio, dica, 6000);
        if (escrito !== null) fonte = "groq";
      } catch (e) {
        descansa("groq-voz", 20000);
        console.log("voz groq: " + (e && e.name === "AbortError" ? "demorou demais" : "erro " + ((e && e.message) || String(e)).slice(0, 160)));
      }
      console.log("voz groq: " + (escrito !== null ? "escreveu" : "não escreveu") + " em " + (Date.now() - t0) + " ms");
    }
    if (escrito === null) {
      if (!env.AI) return json({ ok: false, reason: "stt_erro" });
      let r;
      try {
        r = await env.AI.run("@cf/openai/whisper-large-v3-turbo", entrada);
      } catch (e) {
        // se foi o ajuste de velocidade que o modelo não aceitou, tenta do jeito simples antes de desistir
        try {
          delete entrada.beam_size;
          r = await env.AI.run("@cf/openai/whisper-large-v3-turbo", entrada);
        } catch (e2) {
          return json({ ok: false, reason: "stt_erro" });
        }
      }
      escrito = (r && r.text) || "";
      fonte = "cloudflare";
    }
    const uso = await usoP;
    if (uso && uso.seg + seg > limite) return json({ ok: false, reason: "stt_limite" });
    const gravaStt = env.DB.prepare("INSERT INTO stt_uso (key, dia, seg) VALUES (?, ?, ?) ON CONFLICT (key, dia) DO UPDATE SET seg = seg + ?").bind(key, dia, seg, seg).run().catch(() => {});
    if (CTX && CTX.waitUntil) CTX.waitUntil(gravaStt); else await gravaStt;
    return json({ ok: true, texto: clean(escrito, 600).trim(), fonte });
  }

  // ---- voz da IA pela nuvem (ElevenLabs). A chave fica SÓ no segredo ELEVENLABS_API_KEY; a voz em ELEVENLABS_VOZ.
  if (op === "voz") {
    if (!env.ELEVENLABS_API_KEY) return json({ ok: false, reason: "sem_voz" });
    const vozId = await vozPadrao(env);
    const texto = clean(b.texto, 600).trim();
    if (!texto) return json({ ok: false, reason: "vazio" });
    const dia = new Date(now).toISOString().slice(0, 10);
    const limite = a.rec.role === "owner" ? Number(env.VOZ_LIMITE_DONO || 6000) : Number(env.VOZ_LIMITE_DIA || 800);
    let usoP = null;
    if (a.owner) {
      // dono: confere o limite do dia enquanto a ElevenLabs já está falando (antes eram 3 idas ao banco ANTES da voz)
      if (!vozTabelaOk) {
        await env.DB.prepare("CREATE TABLE IF NOT EXISTS voz_uso (key TEXT NOT NULL, dia TEXT NOT NULL, n INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (key, dia))").run();
        vozTabelaOk = true;
      }
      usoP = env.DB.prepare("SELECT n FROM voz_uso WHERE key = ? AND dia = ?").bind(key, dia).first().catch(() => null);
    } else {
      await env.DB.prepare("CREATE TABLE IF NOT EXISTS voz_uso (key TEXT NOT NULL, dia TEXT NOT NULL, n INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (key, dia))").run();
      const uso0 = await env.DB.prepare("SELECT n FROM voz_uso WHERE key = ? AND dia = ?").bind(key, dia).first();
      if (uso0 && uso0.n + texto.length > limite) return json({ ok: false, reason: "voz_limite" });
      await env.DB.prepare("INSERT INTO voz_uso (key, dia, n) VALUES (?, ?, ?) ON CONFLICT (key, dia) DO UPDATE SET n = n + ?").bind(key, dia, texto.length, texto.length).run();
    }
    let r;
    try {
      r = await falarEleven(env, vozId, texto);
    } catch (e) {
      return json({ ok: false, reason: "voz_erro" });
    }
    if (!r.ok && vozId === VOZ_ANIME.id && r.status === 404) {
      // a Kurumin ainda não está na conta: coloca ela lá pela biblioteca e fala de novo
      const novo = await adicionarDaBiblioteca(env, VOZ_ANIME);
      if (novo) r = await falarEleven(env, novo, texto);
      else vozCache = { falhou: VOZ_ANIME.id, t: 0 };
    }
    if (!r.ok && (r.status === 400 || r.status === 422) && !env.ELEVENLABS_MODELO) {
      // o modelo não aceitou: tenta o multilíngue
      r = await falarEleven(env, vozId, texto, "eleven_multilingual_v2");
    }
    if (!r.ok) {
      // guarda o motivo (só o aviso da ElevenLabs, nunca a chave) pra dar pra ver o que aconteceu
      let det = ""; try { det = (await r.text()).slice(0, 400); } catch (e) {}
      await anotaVoz(env, "falar " + vozId + " -> " + r.status + " " + det);
      // a voz sumiu da conta: esquece e procura de novo na próxima
      if (r.status === 404 || r.status === 400) { try { await env.DB.prepare("DELETE FROM ia_cfg WHERE k = 'voz_id'").run(); } catch (e) {} }
      return json({ ok: false, reason: "voz_erro", status: r.status });
    }
    if (usoP) {
      const uso = await usoP;
      if (uso && uso.n + texto.length > limite) return json({ ok: false, reason: "voz_limite" });
      const gravaVoz = env.DB.prepare("INSERT INTO voz_uso (key, dia, n) VALUES (?, ?, ?) ON CONFLICT (key, dia) DO UPDATE SET n = n + ?").bind(key, dia, texto.length, texto.length).run().catch(() => {});
      if (CTX && CTX.waitUntil) CTX.waitUntil(gravaVoz); else await gravaVoz;
    }
    const bytes = new Uint8Array(await r.arrayBuffer());
    let bin = "";
    for (let i = 0; i < bytes.length; i += 0x8000) bin += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
    return json({ ok: true, audio: btoa(bin) });
  }

  // ---- rank (vitórias, R$, bypass) — o app manda os números dele; ninguém vê mensagens nem pix
  if (op === "rk_enviar") {
    const apelido = clean(b.apelido, 24).trim() || "jogador";
    const dono = a.rec.role === "owner";
    const frase = dono ? clean(b.frase, 60).trim() : "";
    const estilo = dono && ["ouro", "sangue", "brasa", "morte", "raio", "toxico", "gelo", "glitch", "vazio", "aurora", "diamante", "neon"].includes(String(b.estilo)) ? String(b.estilo) : "ouro";
    const num = (v, max) => Math.max(0, Math.min(max, Math.floor(Number(v) || 0)));
    const real = (v) => Math.max(0, Math.min(1e7, Math.round((Number(v) || 0) * 100) / 100));
    const linhas = [];
    // valores jogados: { "3.5": 4, "10": 2 } (valor da fila -> quantas vezes)
    const vals = (x) => {
      const o = {};
      if (x && typeof x.vals === "object") for (const [k, v] of Object.entries(x.vals).slice(0, 30)) {
        const kk = Math.round((Number(k) || 0) * 100) / 100, n = Math.floor(Number(v) || 0);
        if (kk > 0 && kk < 1e5 && n > 0) o[String(kk)] = Math.min(n, 100000);
      }
      return JSON.stringify(o);
    };
    for (const x of Array.isArray(b.pers) ? b.pers.slice(0, 2) : []) {
      const per = String(x.per || "");
      if (per !== "geral" && !/^20\d\d-\d\d$/.test(per)) continue;
      linhas.push(env.DB.prepare(
        "INSERT INTO rank (key, dev, per, apelido, vit, der, valor, byp, seq, t, uso, frase, jog, salas, vals, estilo) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
        "ON CONFLICT(key, dev, per) DO UPDATE SET apelido = excluded.apelido, vit = excluded.vit, der = excluded.der, valor = excluded.valor, byp = excluded.byp, seq = excluded.seq, t = excluded.t, uso = excluded.uso, frase = excluded.frase, jog = excluded.jog, salas = excluded.salas, vals = excluded.vals, estilo = excluded.estilo"
      ).bind(key, dev, per, apelido, num(x.vit, 100000), num(x.der, 100000), real(x.valor), num(x.byp, 1000000), num(x.seq, 10000), now, num(x.uso, 10000000), frase, real(x.jog), num(x.salas, 100000), vals(x), estilo));
    }
    if (linhas.length) await env.DB.batch(linhas);
    return json({ ok: true });
  }
  if (op === "rk_lista") {
    const per = String(b.per || "geral");
    if (per !== "geral" && !/^20\d\d-\d\d$/.test(per)) return json({ ok: false, reason: "per" });
    const ordem = b.por === "byp" ? "r.byp DESC, r.vit DESC" : b.por === "valor" ? "r.valor DESC, r.vit DESC" : b.por === "uso" ? "r.uso DESC, r.vit DESC" : b.por === "jog" ? "r.jog DESC, r.vit DESC" : "r.vit DESC, r.valor DESC";
    // o dono fica sempre em 1º (com o perfil especial); o resto segue a ordem escolhida
    await garanteConta(env);
    const rows = (await env.DB.prepare(
      "SELECT r.key, r.dev, r.apelido, r.vit, r.der, r.valor, r.byp, r.seq, r.uso, r.frase, r.jog, r.salas, r.vals, r.estilo, (r.key = 'OWNER' OR k.role = 'owner') AS dono, " +
      "c.pid, c.xp, c.moldura AS mold, c.foto_t AS fv, k.created_at AS criada, v.ate AS vip " +
      "FROM rank r LEFT JOIN keys k ON k.key = r.key LEFT JOIN conta c ON c.key = r.key LEFT JOIN vip v ON v.key = r.key WHERE r.per = ? AND (r.vit > 0 OR r.der > 0 OR r.byp > 0 OR r.uso > 0 OR r.key = 'OWNER' OR k.role = 'owner') " +
      "ORDER BY dono DESC, " + ordem + " LIMIT 60"
    ).bind(per).all()).results;
    let jaDono = false;
    const lista = [];
    for (const r of rows) {
      if (r.dono) { if (jaDono) continue; jaDono = true; }
      lista.push({ apelido: r.apelido, vit: r.vit, der: r.der, valor: r.valor, byp: r.byp, seq: r.seq, uso: r.uso || 0, dono: !!r.dono, frase: r.dono ? (r.frase || "") : "", jog: r.jog || 0, salas: r.salas || 0, vals: r.vals || "{}", estilo: r.dono ? (r.estilo || "ouro") : "", eu: r.key === key && r.dev === dev,
        pid: r.pid || "", nivel: nivelDe(r.xp || 0), vet: mesesDesde(r.criada, now), mold: r.mold || "", fv: r.fv || 0, vip: (r.vip || 0) > now });
      if (lista.length >= 50) break;
    }
    return json({ ok: true, lista });
  }

  // ---- eventos
  if (op === "ev_lista") {
    const evs = (await env.DB.prepare("SELECT id, nome, quando, valor, vagas, info FROM eventos WHERE quando > ? ORDER BY quando LIMIT 30").bind(now - 6 * 3600000).all()).results;
    const n = (await env.DB.prepare("SELECT evento, COUNT(*) n FROM inscritos GROUP BY evento").all()).results;
    const meus = (await env.DB.prepare("SELECT evento FROM inscritos WHERE key = ? AND dev = ?").bind(key, dev).all()).results;
    const cont = {}, eu = {};
    n.forEach(function (r) { cont[r.evento] = r.n; });
    meus.forEach(function (r) { eu[r.evento] = 1; });
    return json({ ok: true, eventos: evs.map(function (e) { e.inscritos = cont[e.id] || 0; e.eu = !!eu[e.id]; return e; }) });
  }
  if (op === "ev_entrar" || op === "ev_sair") {
    const id = toInt(b.id, 0);
    const e = await env.DB.prepare("SELECT id, vagas, quando FROM eventos WHERE id = ?").bind(id).first();
    if (!e) return json({ ok: false, reason: "not_found" });
    if (op === "ev_sair") {
      await env.DB.prepare("DELETE FROM inscritos WHERE evento = ? AND key = ? AND dev = ?").bind(id, key, dev).run();
      return json({ ok: true });
    }
    if (e.quando < now) return json({ ok: false, reason: "passou" });
    const n = await env.DB.prepare("SELECT COUNT(*) n FROM inscritos WHERE evento = ?").bind(id).first();
    if (e.vagas > 0 && n && n.n >= e.vagas) return json({ ok: false, reason: "lotado" });
    await env.DB.prepare("INSERT OR IGNORE INTO inscritos (evento, key, dev, apelido, t) VALUES (?, ?, ?, ?, ?)").bind(id, key, dev, clean(b.apelido, 24), now).run();
    return json({ ok: true });
  }

  // ---- conta: moedas, nível, missões, dias seguidos, veterano, molduras e foto do rank
  if (op.startsWith("ct_")) return await contaRoute(env, a, b, op, key, dev, now);
  // ---- loja (planos + comprovante do pix) e revendedor
  if (op.startsWith("lj_") || op.startsWith("rv_")) return await lojaRoute(env, a, b, op, key, dev, now);
  // ---- galeria de temas da comunidade
  if (op.startsWith("gl_")) return await galeriaRoute(env, a, b, op, key, now);
  // ---- bot que cria sala no FF (só dono): lê o ID e a senha no print da tela
  if (op === "sala_ler") {
    if (a.rec.role !== "owner") return json({ ok: false, reason: "denied" }, 403);
    const img = String(b.img || "");
    if (img.length < 500 || img.length > 900000 || !/^[A-Za-z0-9+/=]+$/.test(img)) return json({ ok: false, reason: "foto" });
    return json(await salaLer(env, img));
  }
  // ---- sorteio ao vivo
  if (op.startsWith("sr_")) return await sorteioRoute(env, a, b, op, key, dev, now);

  // ---- jeito do app salvo na key (tema, cores, arrumação, ajustes): volta sozinho em outro celular ou ao reinstalar
  if (op === "cfg_salvar" || op === "cfg_pegar") {
    await env.DB.prepare("CREATE TABLE IF NOT EXISTS cfg_key (key TEXT PRIMARY KEY, dados TEXT NOT NULL, t INTEGER NOT NULL)").run();
    if (op === "cfg_salvar") {
      const d = String(b.dados || "");
      if (d.length > 30000) return json({ ok: false, reason: "grande" });
      try { if (typeof JSON.parse(d) !== "object") throw 0; } catch (e) { return json({ ok: false, reason: "bad" }); }
      await env.DB.prepare("INSERT INTO cfg_key (key, dados, t) VALUES (?, ?, ?) ON CONFLICT(key) DO UPDATE SET dados = excluded.dados, t = excluded.t")
        .bind(key, d, now).run();
      return json({ ok: true, t: now });
    }
    const r = await env.DB.prepare("SELECT dados, t FROM cfg_key WHERE key = ?").bind(key).first();
    return json({ ok: true, dados: r ? r.dados : null, t: r ? r.t : 0 });
  }

  // ---- amigos
  const meu = await env.DB.prepare("SELECT codigo, apelido, ligado FROM perfis WHERE key = ? AND dev = ?").bind(key, dev).first();
  if (op === "am_perfil") {
    const apelido = clean(b.apelido, 24).trim();
    const ligado = b.ligado ? 1 : 0;
    const conq = clean(b.conq, 200);
    if (!meu) {
      if (!ligado) return json({ ok: true, perfil: null });
      if (apelido.length < 2) return json({ ok: false, reason: "apelido" });
      for (let i = 0; i < 6; i++) {
        const cod = novoCodigo();
        try {
          await env.DB.prepare("INSERT INTO perfis (key, dev, codigo, apelido, ligado, visto, conq) VALUES (?, ?, ?, ?, 1, ?, ?)").bind(key, dev, cod, apelido, now, conq).run();
          return json({ ok: true, perfil: { codigo: cod, apelido: apelido, ligado: 1 } });
        } catch (e) { /* código repetido: tenta outro */ }
      }
      return json({ ok: false, reason: "server" });
    }
    await env.DB.prepare("UPDATE perfis SET apelido = ?, ligado = ?, conq = ? WHERE key = ? AND dev = ?").bind(apelido.length >= 2 ? apelido : meu.apelido, ligado, conq, key, dev).run();
    return json({ ok: true, perfil: { codigo: meu.codigo, apelido: apelido.length >= 2 ? apelido : meu.apelido, ligado: ligado } });
  }
  if (!meu || !meu.ligado) return json({ ok: false, reason: "sem_perfil" });
  const eu = meu.codigo;
  if (op === "am_lista") {
    const rel = (await env.DB.prepare("SELECT a, b, ok FROM amizades WHERE a = ?1 OR b = ?1 LIMIT 200").bind(eu).all()).results;
    const outros = rel.map(function (r) { return r.a === eu ? r.b : r.a; });
    let perfis = [];
    if (outros.length) {
      const ph = outros.map(function () { return "?"; }).join(",");
      perfis = (await env.DB.prepare("SELECT codigo, apelido, ligado, ativ, visto, conq FROM perfis WHERE codigo IN (" + ph + ")").bind(...outros).all()).results;
    }
    const pm = {};
    perfis.forEach(function (p) { pm[p.codigo] = p; });
    const lista = rel.map(function (r) {
      const o = r.a === eu ? r.b : r.a, p = pm[o] || {};
      const vis = !!p.ligado && r.ok;
      return {
        codigo: o, apelido: p.apelido || "?", estado: r.ok ? "amigo" : r.a === eu ? "enviado" : "recebido",
        online: vis && p.visto > now - ONLINE_MS, ativ: vis ? p.ativ || "" : "", visto: vis ? p.visto || 0 : 0, conq: vis ? p.conq || "" : ""
      };
    });
    return json({ ok: true, eu: { codigo: eu, apelido: meu.apelido }, amigos: lista });
  }
  if (op === "am_add") {
    const cod = clean(b.codigo, 6).toUpperCase();
    if (cod === eu) return json({ ok: false, reason: "voce" });
    const o = await env.DB.prepare("SELECT codigo FROM perfis WHERE codigo = ? AND ligado = 1").bind(cod).first();
    if (!o) return json({ ok: false, reason: "nao_achou" });
    const total = await env.DB.prepare("SELECT COUNT(*) n FROM amizades WHERE a = ? OR b = ?").bind(eu, eu).first();
    if (total && total.n >= 100) return json({ ok: false, reason: "muitos" });
    // se a outra pessoa já tinha pedido, vira amizade na hora
    const volta = await env.DB.prepare("SELECT ok FROM amizades WHERE a = ? AND b = ?").bind(cod, eu).first();
    if (volta) {
      await env.DB.prepare("UPDATE amizades SET ok = 1 WHERE a = ? AND b = ?").bind(cod, eu).run();
      return json({ ok: true, virou: "amigo" });
    }
    await env.DB.prepare("INSERT OR IGNORE INTO amizades (a, b, ok, t) VALUES (?, ?, 0, ?)").bind(eu, cod, now).run();
    return json({ ok: true, virou: "enviado" });
  }
  if (op === "am_aceitar") {
    const cod = clean(b.codigo, 6).toUpperCase();
    await env.DB.prepare("UPDATE amizades SET ok = 1 WHERE a = ? AND b = ?").bind(cod, eu).run();
    return json({ ok: true });
  }
  if (op === "am_remover") {
    const cod = clean(b.codigo, 6).toUpperCase();
    await env.DB.prepare("DELETE FROM amizades WHERE (a = ?1 AND b = ?2) OR (a = ?2 AND b = ?1)").bind(eu, cod).run();
    return json({ ok: true });
  }
  if (op === "am_bora") {
    const cod = clean(b.codigo, 6).toUpperCase();
    const r = await env.DB.prepare("SELECT ok FROM amizades WHERE ((a = ?1 AND b = ?2) OR (a = ?2 AND b = ?1)) AND ok = 1").bind(eu, cod).first();
    if (!r) return json({ ok: false, reason: "nao_amigo" });
    const rec = await env.DB.prepare("SELECT COUNT(*) n FROM toques WHERE para = ? AND de = ? AND t > ?").bind(cod, meu.apelido, now - 60000).first();
    if (rec && rec.n > 0) return json({ ok: false, reason: "espera" });
    await env.DB.prepare("INSERT INTO toques (para, de, t) VALUES (?, ?, ?)").bind(cod, meu.apelido, now).run();
    return json({ ok: true });
  }

  return json({ ok: false, reason: "not_found" }, 404);
}

// ---------------------------------------------------------------- /api (o painel)
async function who(env, req) {
  const k = normKey(req.headers.get("X-Key"));
  if (!k) return null;
  if (await ehDono(env, k)) return { role: "owner", key: "OWNER", label: "aucerola" };
  const r = await env.DB.prepare("SELECT key, role, label, exp, revoked FROM keys WHERE key = ?").bind(k).first();
  if (r && r.role === "staff" && !r.revoked && (!r.exp || r.exp > Date.now())) {
    return { role: "staff", key: r.key, label: r.label || r.key };
  }
  return null;
}

async function targetOf(env, me, keyStr) {
  const k = normKey(keyStr);
  if (k === "OWNER") return me.role === "owner" ? OWNER_REC : null;
  const r = await env.DB.prepare("SELECT key, role, label, exp, max_dev, revoked FROM keys WHERE key = ?").bind(k).first();
  if (!r) return null;
  if (me.role !== "owner" && r.role !== "user") return null;
  return r;
}

/** nome que aparece no painel pra uma linha com key/label/role (a key do dono nao fica na tabela keys) */
function quem(r) {
  if (r.key === "OWNER") {
    r.label = OWNER_REC.label;
    r.role = "owner";
  }
  return r;
}

/** tira IP e pais das linhas quando quem pede e staff */
function semIp(rows, owner) {
  if (owner) return rows;
  for (const r of rows) {
    delete r.ip;
    delete r.country;
  }
  return rows;
}

async function apiRoute(req, env, ip, op) {
  const now = Date.now();
  if (await tooMany(env, ip, now)) return json({ ok: false, reason: "limit" }, 429);
  const me = await who(env, req);
  if (!me) {
    await addFail(env, ip, now);
    return json({ ok: false, reason: "denied" }, 401);
  }
  let b = {};
  try {
    b = await req.json();
  } catch (e) {
    b = {};
  }
  const owner = me.role === "owner";
  const ow = owner ? 1 : 0; // staff so ve keys de usuario
  const FILTRO = "(?2 = 1 OR k.role = 'user')";

  if (op === "me") return json({ ok: true, role: me.role, label: me.label, manutencao: await emManutencao(env), manut_em: await manutMarcada(env), aviso: await avisoAtual(env) });

  // loja: preços, pix, pedidos e revendedores
  if (op.startsWith("loja_") || op.startsWith("pedido") || op.startsWith("revenda_")) return await lojaPainel(env, me, owner, b, op, now);
  // sorteio ao vivo (dono e staff)
  if (op.startsWith("sorteio_")) return json(await sorteioAcao(env, me.key === "OWNER" ? "aucerola" : me.label, b, op.slice(8), now));

  // aviso do dono (faixa no início do app de todo mundo)
  if (op === "aviso") {
    if (!owner) return json({ ok: false, reason: "denied" }, 403);
    const texto = clean(b.texto, 300).trim();
    if (b.apagar || !texto) await env.DB.prepare("DELETE FROM meta WHERE k = 'aviso'").run();
    else await env.DB.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('aviso', ?)").bind(JSON.stringify({ id: now, texto: texto })).run();
    metaLimpa();
    await addLog(env, now, "OWNER", "", ip, 1, b.apagar || !texto ? "aviso_off" : "aviso_on");
    return json({ ok: true, aviso: await avisoAtual(env) });
  }

  // suporte: conversas e diagnósticos (staff só vê keys de usuário)
  if (op === "sup_lista") {
    const conv = (await env.DB.prepare(
      "SELECT m.key, m.dev, MAX(m.t) t, COUNT(*) n, SUM(CASE WHEN m.de = 'user' AND m.lida = 0 THEN 1 ELSE 0 END) novas, " +
      "(SELECT texto FROM msgs x WHERE x.key = m.key AND x.dev = m.dev ORDER BY x.id DESC LIMIT 1) ultima, k.label, k.role, d.brand, d.model " +
      "FROM msgs m LEFT JOIN keys k ON k.key = m.key LEFT JOIN devices d ON d.key = m.key AND d.dev = m.dev " +
      "WHERE (?1 = 1 OR k.role = 'user') GROUP BY m.key, m.dev ORDER BY t DESC LIMIT 100"
    ).bind(ow).all()).results;
    const dg = (await env.DB.prepare(
      "SELECT g.key, g.dev, g.t, g.app, g.dados, k.label, k.role, d.brand, d.model FROM diags g LEFT JOIN keys k ON k.key = g.key " +
      "LEFT JOIN devices d ON d.key = g.key AND d.dev = g.dev WHERE (?1 = 1 OR k.role = 'user') ORDER BY g.id DESC LIMIT 40"
    ).bind(ow).all()).results;
    return json({ ok: true, conversas: conv, diags: dg });
  }
  if (op === "sup_ver" || op === "sup_responder") {
    const t = await targetOf(env, me, b.key);
    if (!t) return json({ ok: false, reason: "denied" }, 403);
    const dev = clean(b.dev, 128).toLowerCase();
    if (op === "sup_responder") {
      const texto = clean(b.texto, 600).trim();
      if (!texto) return json({ ok: false, reason: "vazio" });
      await env.DB.prepare("INSERT INTO msgs (t, key, dev, de, autor, texto) VALUES (?, ?, ?, 'staff', ?, ?)").bind(now, t.key, dev, me.label, texto).run();
    }
    const rows = (await env.DB.prepare("SELECT id, t, de, autor, texto, lida FROM msgs WHERE key = ? AND dev = ? ORDER BY id DESC LIMIT 100").bind(t.key, dev).all()).results;
    await env.DB.prepare("UPDATE msgs SET lida = 1 WHERE key = ? AND dev = ? AND de = 'user' AND lida = 0").bind(t.key, dev).run();
    const dg = await env.DB.prepare("SELECT t, app, dados FROM diags WHERE key = ? AND dev = ? ORDER BY id DESC LIMIT 1").bind(t.key, dev).first();
    return json({ ok: true, msgs: rows.reverse(), diag: dg || null });
  }

  // quanta gente usa cada coisa (últimos 7 dias, um aparelho conta uma vez)
  if (op === "uso") {
    const desde = now - 7 * 86400000;
    const rows = (await env.DB.prepare("SELECT key, dev, st, app FROM sessions WHERE last > ? ORDER BY last DESC LIMIT 5000").bind(desde).all()).results;
    const visto = {}, c = { total: 0, comp: 0, otm: 0, byp: 0, bot: 0, jogo: 0 };
    rows.forEach(function (r) {
      const k = r.key + "|" + r.dev;
      if (visto[k]) return;
      visto[k] = 1;
      c.total++;
      let st = {};
      try { st = JSON.parse(r.st || "{}"); } catch (e) {}
      if (st.comp) c.comp++;
      if (st.otm) c.otm++;
      if (st.byp) c.byp++;
      if (st.bot) c.bot++;
      if (st.jogo) c.jogo++;
    });
    const versoes = (await env.DB.prepare("SELECT app, COUNT(*) n FROM devices WHERE last_seen > ? GROUP BY app ORDER BY n DESC LIMIT 12").bind(desde).all()).results;
    const amigos = await env.DB.prepare("SELECT COUNT(*) n FROM perfis WHERE ligado = 1").first();
    const insc = await env.DB.prepare("SELECT COUNT(*) n FROM inscritos").first();
    const sup = await env.DB.prepare("SELECT COUNT(DISTINCT key || dev) n FROM msgs WHERE t > ?").bind(desde).first();
    return json({ ok: true, uso: c, versoes: versoes, amigos: amigos ? amigos.n : 0, inscritos: insc ? insc.n : 0, suporte: sup ? sup.n : 0 });
  }

  // eventos e campeonatos
  if (op === "ev_lista") {
    const evs = (await env.DB.prepare("SELECT id, nome, quando, valor, vagas, info FROM eventos ORDER BY quando DESC LIMIT 40").all()).results;
    const ins = (await env.DB.prepare(
      "SELECT i.evento, i.key, i.apelido, i.t, k.label FROM inscritos i LEFT JOIN keys k ON k.key = i.key ORDER BY i.t LIMIT 2000"
    ).all()).results;
    const por = {};
    ins.forEach(function (r) { (por[r.evento] = por[r.evento] || []).push({ nome: r.apelido || r.label || r.key, key: owner ? r.key : "", t: r.t }); });
    return json({ ok: true, eventos: evs.map(function (e) { e.lista = por[e.id] || []; return e; }) });
  }
  if (op === "ev_criar") {
    if (!owner) return json({ ok: false, reason: "denied" }, 403);
    const nome = clean(b.nome, 60).trim();
    const quando = toInt(b.quando, 0);
    if (!nome || quando < now - 3600000) return json({ ok: false, reason: "dados" });
    await env.DB.prepare("INSERT INTO eventos (nome, quando, valor, vagas, info, criado) VALUES (?, ?, ?, ?, ?, ?)").bind(
      nome, quando, clean(b.valor, 30), clamp(toInt(b.vagas, 0), 0, 9999), clean(b.info, 300), now
    ).run();
    return json({ ok: true });
  }
  if (op === "ev_apagar") {
    if (!owner) return json({ ok: false, reason: "denied" }, 403);
    const id = toInt(b.id, 0);
    await env.DB.batch([
      env.DB.prepare("DELETE FROM inscritos WHERE evento = ?").bind(id),
      env.DB.prepare("DELETE FROM eventos WHERE id = ?").bind(id),
    ]);
    return json({ ok: true });
  }

  // ligar/desligar manutenção (só o dono). Trava todos menos o dono.
  if (op === "manutencao") {
    if (!owner) return json({ ok: false, reason: "denied" }, 403);
    if (typeof b.ativar === "boolean") {
      await env.DB.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('manutencao', ?)").bind(b.ativar ? "1" : "0").run();
      // ligou ou desligou na mão: a marcada (se tinha) some
      await env.DB.prepare("DELETE FROM meta WHERE k = 'manut_em'").run();
      await addLog(env, now, "OWNER", "", ip, 1, b.ativar ? "manutencao_on" : "manutencao_off");
    }
    // marcar pra daqui a X minutos (0 = desmarcar). O app de todo mundo mostra "manutenção às HH:MM"
    if (typeof b.agendar === "number") {
      const min = Math.max(0, Math.min(7 * 24 * 60, Math.round(b.agendar)));
      if (min > 0) await env.DB.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('manut_em', ?)").bind(String(now + min * 60000)).run();
      else await env.DB.prepare("DELETE FROM meta WHERE k = 'manut_em'").run();
      await addLog(env, now, "OWNER", "", ip, 1, min > 0 ? "manutencao_marcada" : "manutencao_desmarcada");
    }
    metaLimpa();
    return json({ ok: true, manutencao: await emManutencao(env), manut_em: await manutMarcada(env) });
  }

  // trocar a key de dono: precisa ser o dono E ter o código de uso único (a key antiga foi passada pra outras pessoas)
  if (op === "owner_key") {
    if (!owner) return json({ ok: false, reason: "denied" }, 403);
    if (!TROCA_DONO_HASH || now > TROCA_DONO_ATE) return json({ ok: false, reason: "codigo_vencido" });
    const usado = await env.DB.prepare("SELECT v FROM meta WHERE k = 'troca_dono_usada'").first();
    if (usado) return json({ ok: false, reason: "codigo_usado" });
    const cod = normKey(b.codigo);
    if (!cod || !ctEq(await sha256hex(cod), TROCA_DONO_HASH)) {
      await addFail(env, ip, now);
      return json({ ok: false, reason: "codigo" });
    }
    const nova = normKey(b.nova);
    if (!/^[A-Z0-9-]{12,64}$/.test(nova)) return json({ ok: false, reason: "formato" });
    if (await ehDono(env, nova)) return json({ ok: false, reason: "igual" });
    const existe = await env.DB.prepare("SELECT 1 AS x FROM keys WHERE key = ?").bind(nova).first();
    if (existe) return json({ ok: false, reason: "em_uso" });
    await env.DB.batch([
      env.DB.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('owner_key_hash', ?)").bind(await sha256hex(nova)),
      env.DB.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('troca_dono_usada', ?)").bind(String(now)),
    ]);
    metaLimpa();
    await addLog(env, now, "OWNER", "", ip, 1, "owner_key_trocada");
    return json({ ok: true });
  }

  if (op === "list") {
    // limpeza do historico antigo: no maximo 1 vez por hora (antes rodava a cada 15 s com o painel aberto,
    // gastando 4 gravacoes no banco toda vez sem necessidade)
    if (now - ultimaLimpeza > 3600 * 1000) {
      ultimaLimpeza = now;
      await env.DB.batch([
        env.DB.prepare("DELETE FROM log WHERE t < ?").bind(now - KEEP),
        env.DB.prepare("DELETE FROM fails WHERE t < ?").bind(now - WINDOW),
        env.DB.prepare("DELETE FROM events WHERE t < ?").bind(now - KEEP),
        env.DB.prepare("DELETE FROM sessions WHERE last < ?").bind(now - KEEP),
      ]);
    }
    const keys = (
      await env.DB.prepare(
        owner
          ? "SELECT * FROM keys ORDER BY created_at DESC LIMIT 500"
          : "SELECT * FROM keys WHERE role = 'user' ORDER BY created_at DESC LIMIT 500"
      ).all()
    ).results;
    const devs = (
      await env.DB.prepare(
        "SELECT key, dev, brand, model, android, sdk, app, lang, tela, ram, armaz, emu, patch, fuso, cpu, root, ip, country, first_seen, last_seen, n, blocked FROM devices ORDER BY last_seen DESC LIMIT 3000"
      ).all()
    ).results;
    const by = {};
    for (const d of devs) {
      if (!owner) {
        delete d.ip;
        delete d.country;
      }
      (by[d.key] = by[d.key] || []).push(d);
    }
    const out = keys.map((k) => Object.assign({}, k, { devices: by[k.key] || [] }));
    if (owner) out.unshift(Object.assign({}, OWNER_REC, { created_at: 0, created_by: "", devices: by["OWNER"] || [] }));
    return json({ ok: true, me: { role: me.role, label: me.label }, keys: out, now: now, online_ms: ONLINE_MS });
  }

  // quem esta com o app aberto/rodando agora + numeros das ultimas 24 h
  if (op === "live") {
    const rows = (
      await env.DB.prepare(
        "SELECT s.key, s.dev, s.start, s.last, s.fg, s.app, s.ip, s.country, s.st, k.label, k.role, d.brand, d.model, d.android, d.emu, d.root " +
          "FROM sessions s LEFT JOIN keys k ON k.key = s.key LEFT JOIN devices d ON d.key = s.key AND d.dev = s.dev " +
          "WHERE s.last >= ?1 AND " + FILTRO + " ORDER BY s.start DESC LIMIT 300"
      )
        .bind(now - ONLINE_MS, ow)
        .all()
    ).results.map(quem);
    // quem saiu nas ultimas 6 h (pra ver que horas entrou e que horas saiu)
    const recentes = (
      await env.DB.prepare(
        "SELECT s.key, s.dev, s.start, s.last, s.app, s.ip, s.country, k.label, k.role, d.brand, d.model " +
          "FROM sessions s LEFT JOIN keys k ON k.key = s.key LEFT JOIN devices d ON d.key = s.key AND d.dev = s.dev " +
          "WHERE s.last < ?1 AND s.last >= ?3 AND " + FILTRO + " ORDER BY s.last DESC LIMIT 40"
      )
        .bind(now - ONLINE_MS, ow, now - 6 * 3600 * 1000)
        .all()
    ).results.map(quem);
    const dia = now - DAY;
    const r = await env.DB.batch([
      env.DB.prepare(
        "SELECT COUNT(*) AS n FROM log l LEFT JOIN keys k ON k.key = l.key WHERE l.ok = 1 AND l.reason = 'ok' AND l.t >= ?1 AND " + FILTRO
      ).bind(dia, ow),
      env.DB.prepare(
        "SELECT COUNT(*) AS n FROM events e LEFT JOIN keys k ON k.key = e.key WHERE e.kind = 'bypass_aplicou' AND e.t >= ?1 AND " + FILTRO
      ).bind(dia, ow),
      env.DB.prepare(
        "SELECT COUNT(*) AS n, COUNT(DISTINCT s.key || s.dev) AS u FROM sessions s LEFT JOIN keys k ON k.key = s.key WHERE s.start >= ?1 AND " + FILTRO
      ).bind(dia, ow),
    ]);
    const n = (i, c) => (r[i].results[0] && r[i].results[0][c || "n"]) || 0;
    return json({
      ok: true,
      now: now,
      online: semIp(rows, owner),
      recentes: semIp(recentes, owner),
      online_ms: ONLINE_MS,
      stats: { entradas: n(0), aplicados: n(1), sessoes: n(2), pessoas: n(2, "u") },
    });
  }

  // historico: tipo = tudo | entradas | bypass | modos | sessoes; key opcional; antes = paginacao (t)
  if (op === "history") {
    const tipo = ["tudo", "entradas", "bypass", "modos", "sessoes"].indexOf(b.tipo) >= 0 ? b.tipo : "tudo";
    const antes = toInt(b.antes, 0) > 0 ? toInt(b.antes, 0) : now + 1;
    const kf = b.key ? normKey(b.key) : "";
    const lim = 150;
    let items = [];
    if (tipo === "sessoes") {
      items = (
        await env.DB.prepare(
          "SELECT 'sessao' AS tipo, s.start AS t, s.key, s.dev, s.start, s.last, s.fg, s.app, s.ip, s.country, s.st, k.label, k.role, d.brand, d.model " +
            "FROM sessions s LEFT JOIN keys k ON k.key = s.key LEFT JOIN devices d ON d.key = s.key AND d.dev = s.dev " +
            "WHERE s.start < ?1 AND " + FILTRO + " AND (?3 = '' OR s.key = ?3) ORDER BY s.start DESC LIMIT ?4"
        )
          .bind(antes, ow, kf, lim)
          .all()
      ).results;
    } else {
      if (tipo === "tudo" || tipo === "entradas") {
        items = items.concat(
          (
            await env.DB.prepare(
              "SELECT 'entrada' AS tipo, l.t, l.key, l.dev, l.ip, k.label, k.role, d.brand, d.model " +
                "FROM log l LEFT JOIN keys k ON k.key = l.key LEFT JOIN devices d ON d.key = l.key AND substr(d.dev, 1, 12) = l.dev " +
                "WHERE l.ok = 1 AND l.reason = 'ok' AND l.t < ?1 AND " + FILTRO + " AND (?3 = '' OR l.key = ?3) ORDER BY l.t DESC LIMIT ?4"
            )
              .bind(antes, ow, kf, lim)
              .all()
          ).results
        );
      }
      if (tipo !== "entradas") {
        const kinds =
          tipo === "bypass" ? "e.kind LIKE 'bypass%'" : tipo === "modos" ? "(e.kind LIKE 'modo%' OR e.kind = 'recurso')" : "1 = 1";
        items = items.concat(
          (
            await env.DB.prepare(
              "SELECT 'evento' AS tipo, e.t, e.key, e.dev, e.kind, e.detail, k.label, k.role, d.brand, d.model " +
                "FROM events e LEFT JOIN keys k ON k.key = e.key LEFT JOIN devices d ON d.key = e.key AND d.dev = e.dev " +
                "WHERE e.t < ?1 AND " + FILTRO + " AND (?3 = '' OR e.key = ?3) AND " + kinds + " ORDER BY e.t DESC LIMIT ?4"
            )
              .bind(antes, ow, kf, lim)
              .all()
          ).results
        );
      }
      items.sort((a, c) => c.t - a.t);
      items = items.slice(0, lim);
    }
    return json({ ok: true, now: now, items: semIp(items.map(quem), owner), mais: items.length >= lim });
  }

  if (op === "create") {
    const role = b.role === "staff" ? "staff" : "user";
    if (role === "staff" && !owner) return json({ ok: false, reason: "denied" }, 403);
    const count = clamp(toInt(b.count, 1), 1, 50);
    const days = clamp(toInt(b.days, 0), 0, 3650);
    const maxDev = clamp(toInt(b.maxDev, 1), 1, owner ? 99 : 5);
    const label = clean(b.label, 60);
    const exp = days > 0 ? now + days * DAY : null;
    const by = me.key === "OWNER" ? "aucerola" : me.label;
    const made = [];
    for (let i = 0; i < count; i++) {
      for (let tryN = 0; tryN < 3; tryN++) {
        const k = randomKey();
        const r = await env.DB.prepare(
          "INSERT OR IGNORE INTO keys (key, role, label, created_at, created_by, exp, max_dev, revoked) VALUES (?, ?, ?, ?, ?, ?, ?, 0)"
        )
          .bind(k, role, label, now, by, exp, maxDev)
          .run();
        if (r.meta && r.meta.changes > 0) {
          made.push(k);
          break;
        }
      }
    }
    return json({ ok: true, keys: made });
  }

  if (op === "revoke" || op === "reset" || op === "block" || op === "delete" || op === "update") {
    const t = await targetOf(env, me, b.key);
    if (!t) return json({ ok: false, reason: "not_found" }, 404);
    const isOwnerRec = t.key === "OWNER";

    if (op === "revoke") {
      if (isOwnerRec) return json({ ok: false, reason: "denied" }, 403);
      await env.DB.prepare("UPDATE keys SET revoked = ? WHERE key = ?").bind(b.revoked ? 1 : 0, t.key).run();
      return json({ ok: true });
    }
    if (op === "reset") {
      await env.DB.prepare("DELETE FROM devices WHERE key = ?").bind(t.key).run();
      return json({ ok: true });
    }
    if (op === "block") {
      const dev = clean(b.dev, 128).toLowerCase();
      await env.DB.prepare("UPDATE devices SET blocked = ? WHERE key = ? AND dev = ?").bind(b.blocked ? 1 : 0, t.key, dev).run();
      return json({ ok: true });
    }
    if (op === "delete") {
      if (!owner || isOwnerRec) return json({ ok: false, reason: "denied" }, 403);
      await env.DB.batch([
        env.DB.prepare("DELETE FROM devices WHERE key = ?").bind(t.key),
        env.DB.prepare("DELETE FROM sessions WHERE key = ?").bind(t.key),
        env.DB.prepare("DELETE FROM events WHERE key = ?").bind(t.key),
        env.DB.prepare("DELETE FROM keys WHERE key = ?").bind(t.key),
      ]);
      return json({ ok: true });
    }
    if (op === "update") {
      if (isOwnerRec) return json({ ok: false, reason: "denied" }, 403);
      const label = b.label == null ? t.label : clean(b.label, 60);
      const maxDev = b.maxDev == null ? t.max_dev : clamp(toInt(b.maxDev, t.max_dev), 1, owner ? 99 : 5);
      let exp = t.exp;
      if (b.days != null) {
        const d = clamp(toInt(b.days, 0), 0, 3650);
        exp = d > 0 ? now + d * DAY : null;
      }
      await env.DB.prepare("UPDATE keys SET label = ?, max_dev = ?, exp = ? WHERE key = ?").bind(label, maxDev, exp, t.key).run();
      return json({ ok: true });
    }
  }

  if (op === "log") {
    if (!owner) return json({ ok: false, reason: "denied" }, 403);
    const rows = (
      await env.DB.prepare(
        "SELECT l.t, l.key, l.dev, l.ip, l.ok, l.reason, k.label FROM log l LEFT JOIN keys k ON k.key = l.key ORDER BY l.id DESC LIMIT 300"
      ).all()
    ).results;
    return json({ ok: true, log: rows });
  }

  return json({ ok: false, reason: "not_found" }, 404);
}

// ---------------------------------------------------------------- entrada
// fala o texto com a voz (mp3). Modelo rápido (metade dos créditos); ELEVENLABS_MODELO troca, se precisar
function falarEleven(env, vozId, texto, modelo) {
  return fetch("https://api.elevenlabs.io/v1/text-to-speech/" + encodeURIComponent(vozId) + "?output_format=mp3_22050_32", {
    method: "POST",
    headers: { "xi-api-key": env.ELEVENLABS_API_KEY, "content-type": "application/json", accept: "audio/mpeg" },
    body: JSON.stringify({ text: texto, model_id: modelo || env.ELEVENLABS_MODELO || "eleven_flash_v2_5", language_code: "pt", voice_settings: { stability: 0.45, similarity_boost: 0.85, style: 0.3 } }),
  });
}

// anota o último problema da voz (pra conferir pelo banco)
async function anotaVoz(env, msg) {
  try {
    await env.DB.prepare("CREATE TABLE IF NOT EXISTS ia_cfg (k TEXT PRIMARY KEY, v TEXT)").run();
    await env.DB.prepare("INSERT INTO ia_cfg (k, v) VALUES ('voz_erro', ?) ON CONFLICT (k) DO UPDATE SET v = excluded.v").bind(new Date().toISOString() + " " + String(msg).slice(0, 700)).run();
  } catch (e) {}
}

// coloca uma voz da biblioteca da ElevenLabs na conta (precisa do dono dela, achado pela busca)
async function adicionarDaBiblioteca(env, voz) {
  const H = { "xi-api-key": env.ELEVENLABS_API_KEY };
  try {
    const r = await fetch("https://api.elevenlabs.io/v1/shared-voices?" + new URLSearchParams({ page_size: "30", search: voz.nome }).toString(), { headers: H });
    if (!r.ok) { await anotaVoz(env, "buscar " + voz.nome + " -> " + r.status + " " + (await r.text()).slice(0, 300)); return null; }
    const j = await r.json();
    const v = (j.voices || []).find((x) => x.voice_id === voz.id);
    if (!v) { await anotaVoz(env, "buscar " + voz.nome + " -> não achou"); return null; }
    const a = await fetch("https://api.elevenlabs.io/v1/voices/add/" + encodeURIComponent(v.public_owner_id) + "/" + encodeURIComponent(v.voice_id), {
      method: "POST", headers: { ...H, "content-type": "application/json" }, body: JSON.stringify({ new_name: "NOCRY " + voz.nome }),
    });
    if (!a.ok) { await anotaVoz(env, "colocar " + voz.nome + " -> " + a.status + " " + (await a.text()).slice(0, 300)); return null; }
    const k = await a.json();
    const id = k.voice_id || null;
    if (id) { vozCache = { id, t: Date.now() }; try { await env.DB.prepare("INSERT INTO ia_cfg (k, v) VALUES ('voz_id', ?) ON CONFLICT (k) DO UPDATE SET v = excluded.v").bind(id).run(); } catch (e) {} }
    return id;
  } catch (e) { return null; }
}

// voz da IA: UMA voz só, feminina estilo anime (kawaii). Se o dono guardar ELEVENLABS_VOZ, usa ela.
// Sem isso, o servidor procura sozinho na biblioteca da ElevenLabs uma voz de anime feminina fofa,
// coloca na conta uma vez (nome "NOCRY Anime") e guarda o código no banco (não procura de novo).
// ---- IA e escuta grátis em fila (Gemini, Groq, Cloudflare). As chaves ficam SÓ nos segredos GEMINI_API_KEY e GROQ_API_KEY.
// Um serviço que cansou (cota do dia, fora do ar) fica de lado um tempo e o próximo da fila responde.
const frio = {};
/** o último motivo de cada serviço ter falhado (só o código e o começo do aviso, nunca chave) */
const motivoFrio = {};
function descansando(nome) { return (frio[nome] || 0) > Date.now(); }
/** serviço que avisou "acabou a cota do dia": até quando deixar de lado (só vale pro dono, por enquanto) */
const frioDia = {};
function semCotaHoje(nome) { return (frioDia[nome] || 0) > Date.now(); }
function descansa(nome, ms) { frio[nome] = Math.max(frio[nome] || 0, Date.now() + ms); }

async function comPrazo(ms, fn) {
  const ctl = new AbortController();
  const t = setTimeout(() => ctl.abort(), ms);
  try { return await fn(ctl.signal); } finally { clearTimeout(t); }
}

/** o serviço respondeu com erro: anota (sem chave nenhuma) e deixa ele descansar se for cota, chave errada ou queda */
async function respostaRuim(nome, r) {
  let tudo = "";
  try { tudo = (await r.text()).replace(/\s+/g, " ").slice(0, 6000); } catch (e) {}
  const det = tudo.slice(0, 400);
  const ra = Number(r.headers.get("retry-after")) || 0;
  // cota do DIA acabou (ou o modelo não tem cota grátis): não volta em 1 minuto. Pro dono, fica 1 hora de lado
  // pra não gastar tempo tentando a cada pedido (o log do app mostrava o Gemini pulado toda vez).
  const porDia = /PerDay|per[ _]day|limit: 0\b/i.test(tudo);
  if (r.status === 429 && porDia) frioDia[nome] = Date.now() + 3600 * 1000;
  const pausa = r.status === 429 ? Math.min(3600, Math.max(20, ra || 60)) * 1000
    : (r.status === 401 || r.status === 403) ? 600000
    : r.status >= 500 ? 20000 : 0;
  if (pausa) descansa(nome, pausa);
  console.log("ia " + nome + " -> " + r.status + " " + det);
  let msg = det;
  try { const j = JSON.parse(tudo); const e = j && j.error; if (e) msg = typeof e === "string" ? e : (e.message || e.code || det); } catch (e) {}
  motivoFrio[nome] = r.status + " " + String(msg).replace(/(AIza|gsk_|sk-)[A-Za-z0-9_\-]+/g, "***").replace(/[{}"\[\]]/g, "").replace(/\s+/g, " ").trim().slice(0, 110);
  return null;
}

function base64ParaBytes(b64) {
  if (typeof Uint8Array.fromBase64 === "function") return Uint8Array.fromBase64(b64);
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

/** escuta pelo Groq (Whisper). null = não deu (aí o Cloudflare escreve) */
async function ouvirGroq(env, audioB64, dica, ms) {
  const fd = new FormData();
  fd.append("file", new Blob([base64ParaBytes(audioB64)], { type: "audio/wav" }), "fala.wav");
  fd.append("model", env.STT_MODELO_GROQ || "whisper-large-v3-turbo");
  fd.append("language", "pt");
  fd.append("response_format", "json");
  fd.append("temperature", "0");
  if (dica) fd.append("prompt", dica);
  const r = await comPrazo(ms, (signal) => fetch("https://api.groq.com/openai/v1/audio/transcriptions", {
    method: "POST", headers: { authorization: "Bearer " + env.GROQ_API_KEY }, body: fd, signal,
  }));
  if (!r.ok) return respostaRuim("groq-voz", r);
  const d = await r.json();
  return d && typeof d.text === "string" ? d.text : null;
}

/** quanto cada modelo do Gemini pensa antes de responder: o menor que ele aceita (o 3.8 Flash não aceita "minimal", só "low").
 *  Guarda o que funcionou pra não errar de novo. Sem ajuste nenhum ele pensa no "medium" e fica lento. */
const NIVEIS_GEMINI = ["minimal", "low"];
const geminiNivel = {};

// ---------------------------------------------------------------- conta: moedas, nível, missões, veterano, molduras, foto
// Tudo que vale moeda é conferido aqui no servidor: cada prêmio só sai uma vez (tabela conta_premio).
let contaOk = false;
async function garanteConta(env) {
  if (contaOk) return;
  await env.DB.batch([
    env.DB.prepare("CREATE TABLE IF NOT EXISTS conta (key TEXT PRIMARY KEY, pid TEXT, moedas INTEGER NOT NULL DEFAULT 0, xp INTEGER NOT NULL DEFAULT 0, moldura TEXT NOT NULL DEFAULT '', molduras TEXT NOT NULL DEFAULT '[]', foto TEXT, foto_t INTEGER NOT NULL DEFAULT 0, t INTEGER NOT NULL DEFAULT 0)"),
    env.DB.prepare("CREATE TABLE IF NOT EXISTS conta_premio (key TEXT NOT NULL, id TEXT NOT NULL, moedas INTEGER NOT NULL, t INTEGER NOT NULL, PRIMARY KEY (key, id))"),
    env.DB.prepare("CREATE INDEX IF NOT EXISTS conta_pid ON conta (pid)")
  ]);
  contaOk = true;
}
/** nível pela experiência (toda moeda ganha vira experiência): 0→1, 25→2, 100→3, 225→4 ... */
function nivelDe(xp) { return Math.floor(Math.sqrt(Math.max(0, xp) / 25)) + 1; }
function xpDoNivel(n) { return 25 * (n - 1) * (n - 1); }
function mesesDesde(t, now) { t = Number(t) || 0; return t > 0 ? Math.max(0, Math.floor((now - t) / (30 * 86400000))) : 0; }
/** semana no padrão ISO, no horário de Brasília: "2026-49" */
function semanaBR(t) {
  const d = new Date(t - 3 * 3600000);
  const u = new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate()));
  const dia = u.getUTCDay() || 7;
  u.setUTCDate(u.getUTCDate() + 4 - dia);
  const ini = new Date(Date.UTC(u.getUTCFullYear(), 0, 1));
  const n = Math.ceil(((u - ini) / 86400000 + 1) / 7);
  return u.getUTCFullYear() + "-" + (n < 10 ? "0" : "") + n;
}
function diaBR(t) { return new Date(t - 3 * 3600000).toISOString().slice(0, 10).replace(/-/g, ""); }
const MISSOES = [
  { id: "partidas5", nome: "Jogue 5 partidas de Free Fire", meta: 5, tipo: "partidas", moedas: 40 },
  { id: "bypass3", nome: "Use o bypass 3 vezes", meta: 3, tipo: "byp", moedas: 30 },
  { id: "dias4", nome: "Abra o app em 4 dias diferentes", meta: 4, tipo: "dias", moedas: 30 },
  { id: "ia3", nome: "Peça 3 coisas pra IA", meta: 3, tipo: "ia", moedas: 25 },
  { id: "teste1", nome: "Teste o app na Ajuda", meta: 1, tipo: "teste", moedas: 15 },
  { id: "comp2", nome: "Ligue o modo competitivo 2 vezes", meta: 2, tipo: "comp", moedas: 25 },
  { id: "salas5", nome: "Jogue 5 salas pelo bot de fila", meta: 5, tipo: "salas", moedas: 40 },
  { id: "tema1", nome: "Troque o tema no Estúdio", meta: 1, tipo: "tema", moedas: 15 },
  { id: "partidas10", nome: "Jogue 10 partidas de Free Fire", meta: 10, tipo: "partidas", moedas: 70 },
  { id: "salas10", nome: "Jogue 10 salas pelo bot de fila", meta: 10, tipo: "salas", moedas: 70 }
];
/** as 4 missões da semana (mudam toda segunda-feira) */
function missoesDe(sem) {
  const n = Number(sem.split("-")[1]) || 1, ano = Number(sem.split("-")[0]) || 2026;
  const ini = (n * 3 + ano) % MISSOES.length, out = [];
  for (let i = 0; out.length < 4 && i < MISSOES.length; i++) {
    const m = MISSOES[(ini + i * 3) % MISSOES.length];
    if (!out.some((x) => x.id === m.id || x.tipo === m.tipo)) out.push(m);
  }
  return out;
}
const MOLDURAS = { ouro: 200, neon: 300, fogo: 400, gelo: 400, sangue: 500, diamante: 800 };
const PREMIO_DIA = 5, PREMIO_SEQ7 = 40, PREMIO_SEQ30 = 150;

async function contaRoute(env, a, b, op, key, dev, now) {
  await garanteConta(env);
  let c = await env.DB.prepare("SELECT * FROM conta WHERE key = ?").bind(key).first();
  if (!c) {
    const pid = (await sha256hex("pid|" + key)).slice(0, 12);
    await env.DB.prepare("INSERT OR IGNORE INTO conta (key, pid, t) VALUES (?, ?, ?)").bind(key, pid, now).run();
    c = await env.DB.prepare("SELECT * FROM conta WHERE key = ?").bind(key).first();
  }
  const sem = semanaBR(now), hoje = diaBR(now);
  const estado = async () => {
    const cc = await env.DB.prepare("SELECT * FROM conta WHERE key = ?").bind(key).first();
    const pegos = (await env.DB.prepare("SELECT id FROM conta_premio WHERE key = ? AND t > ?").bind(key, now - 40 * 86400000).all()).results.map((r) => r.id);
    let criada = 0;
    try { const kr = await env.DB.prepare("SELECT created_at FROM keys WHERE key = ?").bind(key).first(); criada = kr ? kr.created_at : 0; } catch (e) {}
    const nivel = nivelDe(cc.xp);
    let mols = []; try { mols = JSON.parse(cc.molduras || "[]"); } catch (e) {}
    return {
      ok: true, moedas: cc.moedas, xp: cc.xp, nivel, xp_nivel: xpDoNivel(nivel), xp_prox: xpDoNivel(nivel + 1),
      vet: mesesDesde(criada, now), pid: cc.pid, moldura: cc.moldura, molduras: mols, precos: MOLDURAS, foto_t: cc.foto_t || 0,
      semana: sem, hoje, dia_pego: pegos.indexOf("dia_" + hoje) >= 0,
      missoes: missoesDe(sem).map((m) => Object.assign({}, m, { pego: pegos.indexOf("m_" + sem + "_" + m.id) >= 0 })),
      seq7_pego: pegos.indexOf("seq7_" + sem) >= 0, seq30_pego: pegos.indexOf("seq30_" + hoje.slice(0, 6)) >= 0,
      premios: { dia: PREMIO_DIA, seq7: PREMIO_SEQ7, seq30: PREMIO_SEQ30 }
    };
  };
  if (op === "ct_ver") return json(await estado());

  if (op === "ct_premio") {
    const id = String(b.id || "");
    let moedas = 0;
    if (id === "dia_" + hoje) moedas = PREMIO_DIA;
    else if (id === "seq7_" + sem && Number(b.seq) >= 7) moedas = PREMIO_SEQ7;
    else if (id === "seq30_" + hoje.slice(0, 6) && Number(b.seq) >= 30) moedas = PREMIO_SEQ30;
    else {
      const mm = /^m_(\d{4}-\d{2})_([a-z0-9]+)$/.exec(id);
      if (mm && mm[1] === sem) {
        const m = missoesDe(sem).find((x) => x.id === mm[2]);
        if (m && Number(b.prog) >= m.meta) moedas = m.moedas;
      }
    }
    if (!moedas) return json({ ok: false, reason: "premio" });
    const r = await env.DB.prepare("INSERT OR IGNORE INTO conta_premio (key, id, moedas, t) VALUES (?, ?, ?, ?)").bind(key, id, moedas, now).run();
    if (!r.meta || !r.meta.changes) return json({ ok: false, reason: "ja_pegou" });
    await env.DB.prepare("UPDATE conta SET moedas = moedas + ?, xp = xp + ?, t = ? WHERE key = ?").bind(moedas, moedas, now, key).run();
    const e = await estado(); e.ganhou = moedas;
    return json(e);
  }

  if (op === "ct_moldura") {
    const id = String(b.id || "");
    let mols = []; try { mols = JSON.parse(c.molduras || "[]"); } catch (e) {}
    if (id === "") { await env.DB.prepare("UPDATE conta SET moldura = '' WHERE key = ?").bind(key).run(); return json(await estado()); }
    if (!(id in MOLDURAS)) return json({ ok: false, reason: "moldura" });
    if (mols.indexOf(id) < 0) {
      const preco = MOLDURAS[id];
      // compra: só tira as moedas se tiver o suficiente (numa conta só, sem ficar negativo)
      const r = await env.DB.prepare("UPDATE conta SET moedas = moedas - ? WHERE key = ? AND moedas >= ?").bind(preco, key, preco).run();
      if (!r.meta || !r.meta.changes) return json({ ok: false, reason: "sem_moedas" });
      mols.push(id);
    }
    await env.DB.prepare("UPDATE conta SET molduras = ?, moldura = ? WHERE key = ?").bind(JSON.stringify(mols), id, key).run();
    return json(await estado());
  }

  if (op === "ct_foto") {
    if (b.apagar) { await env.DB.prepare("UPDATE conta SET foto = NULL, foto_t = 0 WHERE key = ?").bind(key).run(); return json(await estado()); }
    const img = String(b.img || "");
    if (img.length < 200 || img.length > 60000 || !/^[A-Za-z0-9+/=]+$/.test(img)) return json({ ok: false, reason: "foto" });
    await env.DB.prepare("UPDATE conta SET foto = ?, foto_t = ? WHERE key = ?").bind(img, now, key).run();
    return json(await estado());
  }

  if (op === "ct_foto_de") {
    const pid = String(b.pid || "");
    if (!/^[a-f0-9]{12}$/.test(pid)) return json({ ok: false, reason: "pid" });
    const r = await env.DB.prepare("SELECT foto, foto_t FROM conta WHERE pid = ?").bind(pid).first();
    return json({ ok: true, img: r && r.foto ? r.foto : "", t: r ? r.foto_t || 0 : 0 });
  }

  // dono ou staff tiram a foto de alguém do rank (foto imprópria)
  if (op === "ct_foto_tirar") {
    if (a.rec.role !== "owner" && a.rec.role !== "staff") return json({ ok: false, reason: "denied" }, 403);
    const pid = String(b.pid || "");
    if (!/^[a-f0-9]{12}$/.test(pid)) return json({ ok: false, reason: "pid" });
    await env.DB.prepare("UPDATE conta SET foto = NULL, foto_t = 0 WHERE pid = ?").bind(pid).run();
    return json({ ok: true });
  }
  return json({ ok: false, reason: "op" });
}

// ---------------------------------------------------------------- loja NOCRY, plano VIP e revendedor
// O dono põe os preços e a chave pix no painel. A pessoa paga pelo pix e manda o comprovante pelo app;
// a staff confere e aprova no painel: aí a key ganha os dias (e o VIP) sozinha e a pessoa recebe aviso no suporte.
const LOJA_PADRAO = {
  pix: "", pix_nome: "", contato: "",
  planos: [
    { id: "dias7", nome: "7 dias", dias: 7, preco: 10, vip: false },
    { id: "dias30", nome: "30 dias", dias: 30, preco: 25, vip: false },
    { id: "vip30", nome: "VIP 30 dias", dias: 30, preco: 40, vip: true }
  ],
  revenda: { "7": 1, "30": 3, "90": 8 }
};
async function lojaCfg(env) {
  try {
    const r = await env.DB.prepare("SELECT v FROM meta WHERE k = 'loja'").first();
    if (r) { const c = JSON.parse(r.v); return Object.assign({}, LOJA_PADRAO, c); }
  } catch (e) {}
  return JSON.parse(JSON.stringify(LOJA_PADRAO));
}
async function vipAte(env, key) {
  try { const r = await env.DB.prepare("SELECT ate FROM vip WHERE key = ?").bind(key).first(); return r ? r.ate : 0; } catch (e) { return 0; }
}
function planoLimpo(p, i) {
  const dias = clamp(toInt(p && p.dias, 0), 1, 3650);
  const preco = Math.max(0, Math.round(Number(p && p.preco) * 100) / 100 || 0);
  const nome = clean(p && p.nome, 40) || (dias + " dias");
  return { id: clean(p && p.id, 20).replace(/[^a-z0-9_]/gi, "") || ("p" + i), nome, dias, preco, vip: !!(p && p.vip) };
}

async function lojaRoute(env, a, b, op, key, dev, now) {
  const cfg = await lojaCfg(env);
  if (op === "lj_ver") {
    const meus = (await env.DB.prepare("SELECT id, t, nome, dias, preco, vip, status, motivo FROM pedidos WHERE key = ? ORDER BY id DESC LIMIT 10").bind(key).all()).results;
    const rv = await env.DB.prepare("SELECT 1 FROM revenda WHERE key = ?").bind(key).first();
    return json({
      ok: true, aberta: !!cfg.pix, pix: cfg.pix, pix_nome: cfg.pix_nome, contato: cfg.contato, planos: cfg.planos,
      meus, vip_ate: await vipAte(env, key), exp: a.rec.exp || 0, revenda: !!rv
    });
  }
  if (op === "lj_pedir") {
    if (!cfg.pix) return json({ ok: false, reason: "fechada" });
    const p = (cfg.planos || []).find((x) => x.id === String(b.plano || ""));
    if (!p) return json({ ok: false, reason: "plano" });
    const img = String(b.img || "");
    if (img.length < 500 || img.length > 400000 || !/^[A-Za-z0-9+/=]+$/.test(img)) return json({ ok: false, reason: "foto" });
    const abertos = await env.DB.prepare("SELECT COUNT(*) n FROM pedidos WHERE key = ? AND status = 'novo'").bind(key).first();
    if (abertos && abertos.n >= 2) return json({ ok: false, reason: "muitos" });
    await env.DB.prepare("INSERT INTO pedidos (t, key, dev, plano, nome, dias, preco, vip, img) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
      .bind(now, key, dev, p.id, p.nome, p.dias, p.preco, p.vip ? 1 : 0, img).run();
    return json({ ok: true });
  }

  // ---- revendedor: cria keys gastando os créditos que o dono deu
  const rv = await env.DB.prepare("SELECT * FROM revenda WHERE key = ?").bind(key).first();
  if (!rv) return json({ ok: false, reason: "denied" }, 403);
  const custos = cfg.revenda || LOJA_PADRAO.revenda;
  if (op === "rv_ver") {
    const keys = (await env.DB.prepare(
      "SELECT r.k, r.dias, r.label, r.t, k.exp, k.revoked, (SELECT COUNT(*) FROM devices d WHERE d.key = r.k) AS usada FROM revenda_keys r LEFT JOIN keys k ON k.key = r.k WHERE r.rev = ? ORDER BY r.t DESC LIMIT 60"
    ).bind(key).all()).results;
    return json({ ok: true, nome: rv.nome, creditos: rv.creditos, vendidas: rv.vendidas, custos, keys });
  }
  if (op === "rv_criar") {
    const dias = String(toInt(b.dias, 0));
    const custo = toInt(custos[dias], 0);
    if (!custo) return json({ ok: false, reason: "dias" });
    const label = clean(b.label, 40);
    const r = await env.DB.prepare("UPDATE revenda SET creditos = creditos - ?, vendidas = vendidas + 1 WHERE key = ? AND creditos >= ?").bind(custo, key, custo).run();
    if (!r.meta || !r.meta.changes) return json({ ok: false, reason: "sem_creditos" });
    let feita = "";
    for (let i = 0; i < 3 && !feita; i++) {
      const k = randomKey();
      const ins = await env.DB.prepare("INSERT OR IGNORE INTO keys (key, role, label, created_at, created_by, exp, max_dev, revoked) VALUES (?, 'user', ?, ?, ?, ?, 1, 0)")
        .bind(k, label || ("revenda " + rv.nome), now, "revenda " + rv.nome, now + Number(dias) * DAY).run();
      if (ins.meta && ins.meta.changes) feita = k;
    }
    if (!feita) {
      await env.DB.prepare("UPDATE revenda SET creditos = creditos + ?, vendidas = vendidas - 1 WHERE key = ?").bind(custo, key).run();
      return json({ ok: false, reason: "server" });
    }
    await env.DB.prepare("INSERT INTO revenda_keys (k, rev, dias, label, t) VALUES (?, ?, ?, ?, ?)").bind(feita, key, Number(dias), label, now).run();
    const n = await env.DB.prepare("SELECT creditos FROM revenda WHERE key = ?").bind(key).first();
    return json({ ok: true, key: feita, creditos: n ? n.creditos : 0 });
  }
  return json({ ok: false, reason: "op" });
}

async function avisaComprador(env, key, dev, texto) {
  await env.DB.prepare("INSERT INTO msgs (t, key, dev, de, autor, texto) VALUES (?, ?, ?, 'staff', 'Loja NOCRY', ?)").bind(Date.now(), key, dev, texto).run();
}

async function lojaPainel(env, me, owner, b, op, now) {
  if (op === "loja_cfg") return json({ ok: true, cfg: await lojaCfg(env) });
  if (op === "loja_cfg_salvar") {
    if (!owner) return json({ ok: false, reason: "denied" }, 403);
    const c = b.cfg || {};
    const planos = (Array.isArray(c.planos) ? c.planos : []).slice(0, 8).map(planoLimpo);
    const rev = {};
    for (const d of ["7", "30", "90"]) rev[d] = clamp(toInt(c.revenda && c.revenda[d], 0), 0, 999);
    const cfg = { pix: clean(c.pix, 120), pix_nome: clean(c.pix_nome, 60), contato: clean(c.contato, 160), planos, revenda: rev };
    await env.DB.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('loja', ?)").bind(JSON.stringify(cfg)).run();
    return json({ ok: true, cfg });
  }
  if (op === "pedidos") {
    const novos = (await env.DB.prepare(
      "SELECT p.id, p.t, p.key, p.dev, p.nome, p.dias, p.preco, p.vip, p.img, p.status, k.label, d.brand, d.model FROM pedidos p LEFT JOIN keys k ON k.key = p.key LEFT JOIN devices d ON d.key = p.key AND d.dev = p.dev WHERE p.status = 'novo' ORDER BY p.id LIMIT 30"
    ).all()).results;
    const feitos = (await env.DB.prepare("SELECT id, t, t2, key, nome, preco, status, por, motivo FROM pedidos WHERE status != 'novo' ORDER BY id DESC LIMIT 30").all()).results;
    const soma = await env.DB.prepare("SELECT COALESCE(SUM(preco), 0) s, COUNT(*) n FROM pedidos WHERE status = 'ok' AND t2 > ?").bind(now - 30 * DAY).first();
    const esc = (x) => owner ? x : Object.assign({}, x, { key: String(x.key || "").slice(0, 4) + "…" });
    return json({ ok: true, novos: novos.map(esc), feitos: feitos.map(esc), mes: { soma: soma ? soma.s : 0, n: soma ? soma.n : 0 } });
  }
  if (op === "pedido_ok" || op === "pedido_nao") {
    const p = await env.DB.prepare("SELECT * FROM pedidos WHERE id = ? AND status = 'novo'").bind(toInt(b.id, 0)).first();
    if (!p) return json({ ok: false, reason: "not_found" }, 404);
    const por = me.key === "OWNER" ? "aucerola" : me.label;
    if (op === "pedido_nao") {
      const motivo = clean(b.motivo, 160) || "o comprovante não confere";
      await env.DB.prepare("UPDATE pedidos SET status = 'recusado', por = ?, t2 = ?, motivo = ?, img = NULL WHERE id = ?").bind(por, now, motivo, p.id).run();
      await avisaComprador(env, p.key, p.dev, "Seu pedido (" + p.nome + ") não foi aprovado: " + motivo + ". Se pagou certo, responda aqui com o comprovante.");
      return json({ ok: true });
    }
    // aprova: soma os dias na key (a partir de hoje se já venceu) e o VIP
    const k = await env.DB.prepare("SELECT exp FROM keys WHERE key = ?").bind(p.key).first();
    if (k && k.exp) await env.DB.prepare("UPDATE keys SET exp = ?, revoked = 0 WHERE key = ?").bind(Math.max(k.exp, now) + p.dias * DAY, p.key).run();
    if (p.vip) {
      const v = await vipAte(env, p.key);
      await env.DB.prepare("INSERT OR REPLACE INTO vip (key, ate) VALUES (?, ?)").bind(p.key, Math.max(v, now) + p.dias * DAY).run();
    }
    await env.DB.prepare("UPDATE pedidos SET status = 'ok', por = ?, t2 = ?, img = NULL WHERE id = ?").bind(por, now, p.id).run();
    await avisaComprador(env, p.key, p.dev, "Pagamento aprovado! " + p.nome + (p.vip && !/vip/i.test(p.nome) ? " com VIP" : "") + " já está na sua key. Obrigado por apoiar o NOCRY.");
    return json({ ok: true });
  }
  // revendedores: só o dono
  if (!owner) return json({ ok: false, reason: "denied" }, 403);
  if (op === "revenda_lista") {
    const l = (await env.DB.prepare("SELECT key, nome, creditos, vendidas, t FROM revenda ORDER BY t DESC").all()).results;
    return json({ ok: true, lista: l });
  }
  if (op === "revenda_salvar") {
    const k = normKey(b.key);
    if (!k) return json({ ok: false, reason: "key" });
    if (b.remover) { await env.DB.prepare("DELETE FROM revenda WHERE key = ?").bind(k).run(); return json({ ok: true }); }
    const existe = await env.DB.prepare("SELECT key FROM keys WHERE key = ?").bind(k).first();
    if (!existe) return json({ ok: false, reason: "not_found" }, 404);
    const nome = clean(b.nome, 30) || "revenda";
    const mais = clamp(toInt(b.creditos, 0), -9999, 9999);
    await env.DB.prepare("INSERT INTO revenda (key, nome, creditos, vendidas, t) VALUES (?, ?, MAX(0, ?), 0, ?) ON CONFLICT(key) DO UPDATE SET nome = excluded.nome, creditos = MAX(0, revenda.creditos + ?)")
      .bind(k, nome, mais, now, mais).run();
    return json({ ok: true });
  }
  return json({ ok: false, reason: "not_found" }, 404);
}

/** site do NOCRY: o que o app faz e os planos (preços vêm da loja do painel) */
function siteHtml(cfg) {
  const e = (x) => String(x == null ? "" : x).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  const brl = (v) => "R$ " + Number(v || 0).toFixed(2).replace(".", ",");
  // enquanto o dono não pôs a chave pix no painel, o site não mostra preço nenhum (os do padrão são só exemplo)
  const planos = !cfg.pix ? '<li class="plano"><h3>Em breve</h3><p>Os planos aparecem aqui assim que a loja abrir.</p></li>' : (cfg.planos || []).map((p) =>
    '<li class="plano' + (p.vip ? " vip" : "") + '"><h3>' + e(p.nome) + '</h3><p class="preco">' + brl(p.preco) + '</p><p>' +
    (p.vip ? "Tudo do app, temas exclusivos, selo VIP no rank e o dobro de pedidos pra IA." : "Tudo do app liberado por " + e(p.dias) + " dias.") + "</p></li>").join("");
  const contato = cfg.contato ? '<p class="contato">Pra comprar ou tirar dúvida: <strong>' + e(cfg.contato) + "</strong></p>" : "";
  return `<!doctype html><html lang="pt-BR"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>NOCRY — o app de quem joga Free Fire valendo</title><meta name="description" content="Modo competitivo, bypass, bot de fila, IA e rank pra quem joga Free Fire.">
<link rel="preconnect" href="https://fonts.googleapis.com"><link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link href="https://fonts.googleapis.com/css2?family=Chakra+Petch:wght@500;700&family=Inter:wght@400;600&display=swap" rel="stylesheet">
<style>
:root{--f:#06070a;--c:#0f1218;--l:#222836;--t:#eef1f7;--m:#8a93a6;--a:#ff2a4d;--b:#ffb23f}
*{box-sizing:border-box}body{margin:0;background:var(--f);color:var(--t);font:16px/1.6 Inter,system-ui,sans-serif}
main{max-width:980px;margin:0 auto;padding:56px 22px 80px}
.marca{font:700 15px "Chakra Petch",sans-serif;letter-spacing:.32em;color:var(--a)}
h1{font:700 clamp(40px,8vw,84px)/.95 "Chakra Petch",sans-serif;margin:18px 0 18px;max-width:14ch}
.sub{color:var(--m);max-width:56ch;font-size:18px}
.mira{width:120px;height:120px;border:2px solid var(--a);border-radius:50%;position:relative;margin:36px 0 8px}
.mira:before,.mira:after{content:"";position:absolute;background:var(--a)}.mira:before{left:50%;top:-14px;bottom:-14px;width:2px}.mira:after{top:50%;left:-14px;right:-14px;height:2px}
h2{font:700 26px "Chakra Petch",sans-serif;margin:64px 0 16px}
.coisas{display:grid;grid-template-columns:repeat(auto-fit,minmax(210px,1fr));gap:2px;background:var(--l);border:2px solid var(--l)}
.coisas div{background:var(--c);padding:20px}.coisas b{display:block;font:700 17px "Chakra Petch",sans-serif;margin-bottom:6px}.coisas span{color:var(--m);font-size:15px}
ul{list-style:none;padding:0;margin:0;display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:14px}
.plano{border:2px solid var(--l);padding:22px;background:var(--c)}.plano.vip{border-color:var(--b)}
.plano h3{margin:0;font:700 19px "Chakra Petch",sans-serif}.plano.vip h3{color:var(--b)}.preco{font:700 34px "Chakra Petch",sans-serif;margin:10px 0}
.plano p:last-child{color:var(--m);font-size:15px;margin:0}
.contato{margin-top:26px;color:var(--m)}.contato strong{color:var(--t)}
footer{margin-top:70px;color:var(--m);font-size:13px}
@media (prefers-reduced-motion:no-preference){.mira{animation:g 6s linear infinite}@keyframes g{to{transform:rotate(360deg)}}}
</style></head><body><main>
<div class="marca">NOCRY</div><div class="mira" aria-hidden="true"></div>
<h1>Seu celular pronto pra partida valendo.</h1>
<p class="sub">O NOCRY deixa o toque mais rápido, limpa o celular antes de jogar, acha as salas pra você no Discord e mostra quem está ganhando no rank.</p>
<h2>O que vem no app</h2>
<div class="coisas">
<div><b>Modo competitivo</b><span>Toque e arrasto mais rápidos com um botão.</span></div>
<div><b>Bot de fila</b><span>Entra nas filas de aposta e acha o ID e a senha da sala.</span></div>
<div><b>IA do NOCRY</b><span>Você escreve do seu jeito e o app faz.</span></div>
<div><b>Otimização</b><span>Fecha o que pesa e protege suas mensagens.</span></div>
<div><b>Rank e missões</b><span>Moedas, nível, molduras e quem mais ganhou no mês.</span></div>
<div><b>Caderninho</b><span>Saldo das apostas do dia, da semana e do mês.</span></div>
</div>
<h2>Planos</h2><ul>${planos}</ul>${contato}
<footer>NOCRY · o pagamento é por pix e o comprovante vai pelo próprio app, na Loja.</footer>
</main></body></html>`;
}

// ---------------------------------------------------------------- bot de criar sala (só dono)
async function salaLer(env, img) {
  const sistema = "Você lê prints do Free Fire na tela da sala personalizada (custom room) que acabou de ser criada. " +
    "Ache o ID da sala (só números, normalmente de 6 a 12 dígitos, perto de \"ID\" ou \"ID da sala\") e a senha (perto de \"Senha\" ou \"Password\"). " +
    "Responda SÓ um JSON assim: {\"id\":\"123456789\",\"senha\":\"55\"}. Se não achar algum, deixe vazio. Nunca invente números.";
  const msgs = [{ role: "user", content: "Leia o ID e a senha da sala nesse print." }];
  let txt = null;
  if (env.GEMINI_API_KEY) { try { txt = await pensarGemini(env, "gemini-lite", env.IA_MODELO_GEMINI_LITE || "gemini-flash-lite-latest", sistema, msgs, img, 15000); } catch (e) {} }
  if (!txt && env.AI) { try { txt = await pensarCloudflare(env, sistema, msgs, img, 15000); } catch (e) {} }
  if (!txt) return { ok: false, reason: "ia" };
  let j = {};
  try { const m = /\{[\s\S]*\}/.exec(txt); j = m ? JSON.parse(m[0]) : {}; } catch (e) {}
  const id = String(j.id || "").replace(/\D/g, "");
  const senha = clean(String(j.senha || ""), 20);
  if (id.length < 5 || id.length > 14) return { ok: false, reason: "sem_id", senha };
  return { ok: true, id, senha };
}

// ---------------------------------------------------------------- galeria de temas da comunidade
// Cada um posta o visual do Estúdio (só cores, formato, fonte e efeitos: nada de foto) e os outros curtem e usam.
const VISUAL_CAMPOS = { a1: "n", a2: "n", base: "n", ang: "n", cartao: "s", fonte: "s", fonteTexto: "s", raio: "n", borda: "n", brilho: "n", vidro: "n",
  preset: "s", escuro: "n", blur: "n", scanner: "b", particulas: "b", pulso: "b", maiusc: "b", escala: "n" };
function visualLimpo(txt) {
  let j; try { j = JSON.parse(String(txt || "")); } catch (e) { return null; }
  if (!j || typeof j !== "object" || Array.isArray(j)) return null;
  const out = {};
  for (const k in VISUAL_CAMPOS) {
    if (!(k in j)) continue;
    const t = VISUAL_CAMPOS[k], v = j[k];
    if (t === "n" && Number.isFinite(Number(v))) out[k] = Math.trunc(Number(v));
    else if (t === "s" && typeof v === "string") out[k] = clean(v, 30);
    else if (t === "b") out[k] = !!v;
  }
  return "a1" in out && "a2" in out ? out : null;
}
async function galeriaRoute(env, a, b, op, key, now) {
  const staff = a.rec.role === "owner" || a.rec.role === "staff";
  if (op === "gl_lista") {
    const ordem = b.ordem === "novos" ? "g.id DESC" : "g.curtidas DESC, g.id DESC";
    const l = (await env.DB.prepare(
      "SELECT g.id, g.t, g.apelido, g.nome, g.visual, g.curtidas, g.key = ? AS minha, (SELECT 1 FROM galeria_curtida c WHERE c.gid = g.id AND c.key = ?) AS curti FROM galeria g WHERE g.oculto = 0 ORDER BY " + ordem + " LIMIT 60"
    ).bind(key, key).all()).results;
    return json({ ok: true, staff, lista: l.map((x) => ({ id: x.id, t: x.t, apelido: x.apelido || "alguém", nome: x.nome, visual: x.visual, curtidas: x.curtidas, minha: !!x.minha, curti: !!x.curti })) });
  }
  if (op === "gl_postar") {
    const v = visualLimpo(b.visual);
    const nome = clean(b.nome, 30);
    if (!v || !nome) return json({ ok: false, reason: "visual" });
    const hoje = await env.DB.prepare("SELECT COUNT(*) n FROM galeria WHERE key = ? AND t > ?").bind(key, now - DAY).first();
    if (hoje && hoje.n >= 3) return json({ ok: false, reason: "limite" });
    const ativos = await env.DB.prepare("SELECT COUNT(*) n FROM galeria WHERE key = ? AND oculto = 0").bind(key).first();
    if (ativos && ativos.n >= 12) return json({ ok: false, reason: "cheio" });
    await env.DB.prepare("INSERT INTO galeria (t, key, apelido, nome, visual) VALUES (?, ?, ?, ?, ?)").bind(now, key, clean(b.apelido, 24) || null, nome, JSON.stringify(v)).run();
    return json({ ok: true });
  }
  const id = toInt(b.id, 0);
  if (op === "gl_curtir") {
    const r = await env.DB.prepare("INSERT OR IGNORE INTO galeria_curtida (gid, key) VALUES (?, ?)").bind(id, key).run();
    if (r.meta && r.meta.changes) await env.DB.prepare("UPDATE galeria SET curtidas = curtidas + 1 WHERE id = ?").bind(id).run();
    else {
      await env.DB.prepare("DELETE FROM galeria_curtida WHERE gid = ? AND key = ?").bind(id, key).run();
      await env.DB.prepare("UPDATE galeria SET curtidas = MAX(0, curtidas - 1) WHERE id = ?").bind(id).run();
    }
    return json({ ok: true });
  }
  if (op === "gl_apagar") {
    const r = staff
      ? await env.DB.prepare("UPDATE galeria SET oculto = 1 WHERE id = ?").bind(id).run()
      : await env.DB.prepare("UPDATE galeria SET oculto = 1 WHERE id = ? AND key = ?").bind(id, key).run();
    return json({ ok: !!(r.meta && r.meta.changes) });
  }
  return json({ ok: false, reason: "op" });
}

// ---------------------------------------------------------------- sorteio ao vivo
// O dono (ou a staff) cria um sorteio com prêmio e hora; quem tem key entra pelo app; na hora a roleta gira
// no app de todo mundo ao mesmo tempo e mostra quem ganhou. Se o prêmio for dias de key, entram sozinhos.
/** o que é igual pra todo mundo no ping (último evento e o sorteio do momento): lido no máximo a cada 10 s */
let GLOB = null, GLOB_T = 0;
async function globaisPing(env, now) {
  if (GLOB && now - GLOB_T < 10000) return GLOB;
  const ev = await env.DB.prepare("SELECT MAX(id) m FROM eventos").first();
  let so = null;
  try {
    so = await env.DB.prepare(
      "SELECT s.id, s.premio, s.dias, s.fim, s.status, s.girado_em, s.vencedor, s.venc_key, s.por, (SELECT COUNT(*) FROM sorteio_part p WHERE p.sid = s.id) AS n " +
      "FROM sorteio s WHERE s.status = 'aberto' OR (s.status = 'girado' AND s.girado_em > ?) ORDER BY s.id DESC LIMIT 1"
    ).bind(now - 20 * 60000).first();
    if (so && so.status === "aberto" && so.fim <= now) {      // passou da hora: gira sozinho e lê de novo
      await girarSorteio(env, so.id, so.por || "auto", now);
      so = await env.DB.prepare(
        "SELECT s.id, s.premio, s.dias, s.fim, s.status, s.girado_em, s.vencedor, s.venc_key, s.por, (SELECT COUNT(*) FROM sorteio_part p WHERE p.sid = s.id) AS n FROM sorteio s WHERE s.id = ? AND s.status != 'cancelado'"
      ).bind(so.id).first();
    }
  } catch (e) { so = null; }
  GLOB = { evmax: ev && ev.m ? ev.m : 0, sorteio: so || null };
  GLOB_T = now;
  return GLOB;
}

async function sorteioAgora(env, key, now) {
  const s = await env.DB.prepare(
    "SELECT s.*, (SELECT COUNT(*) FROM sorteio_part p WHERE p.sid = s.id) AS n, (SELECT 1 FROM sorteio_part p WHERE p.sid = s.id AND p.key = ?) AS eu " +
    "FROM sorteio s WHERE s.status = 'aberto' OR (s.status = 'girado' AND s.girado_em > ?) ORDER BY s.id DESC LIMIT 1"
  ).bind(key, now - 20 * 60000).first();
  if (!s) return null;
  if (s.status === "aberto" && s.fim <= now) {      // passou da hora: gira sozinho
    await girarSorteio(env, s.id, s.por || "auto", now);
    return await sorteioAgora(env, key, now);
  }
  return { id: s.id, premio: s.premio, dias: s.dias, fim: s.fim, status: s.status, girado_em: s.girado_em || 0, vencedor: s.vencedor || "",
    ganhei: !!(s.venc_key && s.venc_key === key), n: s.n, eu: !!s.eu };
}
async function girarSorteio(env, id, por, now) {
  const parts = (await env.DB.prepare("SELECT key, dev, apelido FROM sorteio_part WHERE sid = ?").bind(id).all()).results;
  if (!parts.length) {
    await env.DB.prepare("UPDATE sorteio SET status = 'cancelado', girado_em = ? WHERE id = ? AND status = 'aberto'").bind(now, id).run();
    GLOB = null;
    return { ok: false, reason: "ninguem" };
  }
  const rnd = new Uint32Array(1); crypto.getRandomValues(rnd);
  const v = parts[rnd[0] % parts.length];
  const r = await env.DB.prepare("UPDATE sorteio SET status = 'girado', girado_em = ?, vencedor = ?, venc_key = ?, por = ? WHERE id = ? AND status = 'aberto'")
    .bind(now, v.apelido, v.key, por, id).run();
  if (!r.meta || !r.meta.changes) return { ok: false, reason: "ja_girou" };
  GLOB = null;
  const s = await env.DB.prepare("SELECT premio, dias FROM sorteio WHERE id = ?").bind(id).first();
  if (s && s.dias > 0) {
    const k = await env.DB.prepare("SELECT exp FROM keys WHERE key = ?").bind(v.key).first();
    if (k && k.exp) await env.DB.prepare("UPDATE keys SET exp = ? WHERE key = ?").bind(Math.max(k.exp, now) + s.dias * DAY, v.key).run();
  }
  await env.DB.prepare("INSERT INTO msgs (t, key, dev, de, autor, texto) VALUES (?, ?, ?, 'staff', 'Sorteio NOCRY', ?)")
    .bind(now, v.key, v.dev, "Você ganhou o sorteio: " + (s ? s.premio : "") + "!" + (s && s.dias > 0 ? " Os " + s.dias + " dias já estão na sua key." : " A staff vai falar com você aqui.")).run();
  return { ok: true, vencedor: v.apelido };
}
/** ações do dono e da staff (painel e app): criar, girar, cancelar, ver */
async function sorteioAcao(env, por, b, acao, now) {
  if (acao === "criar") {
    const aberto = await env.DB.prepare("SELECT id FROM sorteio WHERE status = 'aberto'").first();
    if (aberto) return { ok: false, reason: "ja_tem" };
    const premio = clean(b.premio, 80);
    if (!premio) return { ok: false, reason: "premio" };
    const min = clamp(toInt(b.minutos, 10), 1, 7 * 24 * 60);
    await env.DB.prepare("INSERT INTO sorteio (t, premio, dias, fim, por) VALUES (?, ?, ?, ?, ?)").bind(now, premio, clamp(toInt(b.dias, 0), 0, 365), now + min * 60000, por).run();
    GLOB = null;
    return { ok: true };
  }
  const s = await env.DB.prepare("SELECT * FROM sorteio WHERE status = 'aberto' ORDER BY id DESC LIMIT 1").first();
  if (acao === "girar") return s ? await girarSorteio(env, s.id, por, now) : { ok: false, reason: "nenhum" };
  if (acao === "cancelar") {
    if (!s) return { ok: false, reason: "nenhum" };
    await env.DB.prepare("UPDATE sorteio SET status = 'cancelado', girado_em = ? WHERE id = ?").bind(now, s.id).run();
    GLOB = null;
    return { ok: true };
  }
  if (acao === "ver") {
    const ult = (await env.DB.prepare("SELECT s.id, s.t, s.premio, s.dias, s.fim, s.status, s.girado_em, s.vencedor, (SELECT COUNT(*) FROM sorteio_part p WHERE p.sid = s.id) AS n FROM sorteio s ORDER BY s.id DESC LIMIT 10").all()).results;
    return { ok: true, lista: ult };
  }
  return { ok: false, reason: "op" };
}
async function sorteioRoute(env, a, b, op, key, dev, now) {
  const staff = a.rec.role === "owner" || a.rec.role === "staff";
  if (op === "sr_ver") {
    const so = await sorteioAgora(env, key, now);
    let nomes = [];
    if (so) nomes = (await env.DB.prepare("SELECT apelido FROM sorteio_part WHERE sid = ? ORDER BY t LIMIT 40").bind(so.id).all()).results.map((x) => x.apelido);
    return json({ ok: true, staff, sorteio: so, nomes });
  }
  if (op === "sr_entrar") {
    const s = await env.DB.prepare("SELECT id, fim FROM sorteio WHERE status = 'aberto' ORDER BY id DESC LIMIT 1").first();
    if (!s || s.fim <= now) return json({ ok: false, reason: "fechado" });
    const apelido = clean(b.apelido, 24) || ("jogador " + key.slice(-4));
    await env.DB.prepare("INSERT OR IGNORE INTO sorteio_part (sid, key, dev, apelido, t) VALUES (?, ?, ?, ?, ?)").bind(s.id, key, dev, apelido, now).run();
    return json({ ok: true });
  }
  if (!staff) return json({ ok: false, reason: "denied" }, 403);
  const quem = a.rec.role === "owner" ? "aucerola" : (a.rec.label || "staff");
  if (op === "sr_criar") return json(await sorteioAcao(env, quem, b, "criar", now));
  if (op === "sr_girar") return json(await sorteioAcao(env, quem, b, "girar", now));
  if (op === "sr_cancelar") return json(await sorteioAcao(env, quem, b, "cancelar", now));
  return json({ ok: false, reason: "op" });
}

// ---------------------------------------------------------------- atendente automático do suporte
// A IA responde primeiro no "Falar com a staff". Não atropela a staff: se uma pessoa da staff respondeu nos
// últimos 30 min, fica quieta. Assuntos de dinheiro, key e bloqueio ela passa pra staff.
const IA_ATENDENTE = "IA do NOCRY";
async function atendenteAuto(env, key, dev, texto, now) {
  if (!env.GEMINI_API_KEY && !env.GROQ_API_KEY && !env.AI) return;
  const st = await env.DB.prepare("SELECT MAX(t) m FROM msgs WHERE key = ? AND dev = ? AND de = 'staff' AND autor != ?").bind(key, dev, IA_ATENDENTE).first();
  if (st && st.m && now - st.m < 30 * 60000) return;
  const hist = (await env.DB.prepare("SELECT de, autor, texto FROM msgs WHERE key = ? AND dev = ? ORDER BY id DESC LIMIT 8").bind(key, dev).all()).results.reverse();
  let diag = null;
  try { diag = await env.DB.prepare("SELECT dados, t FROM diags WHERE key = ? AND dev = ? ORDER BY id DESC LIMIT 1").bind(key, dev).first(); } catch (e) {}
  const sistema =
    "Você é o atendente automático do suporte do app NOCRY (app Android de jogadores de Free Fire). Responda em português do Brasil bem simples, " +
    "curto (até 4 frases), sem markdown e sem listas com símbolos. O app tem: Conexão (ligar a depuração sem fio, parear pela notificação do NOCRY e conectar o ADB), " +
    "Ajuda (testar o app com 1 toque), bypass, modo competitivo, otimização, bot de fila (entra nas filas de aposta pelo Discord), caderninho, partidas, rank, eventos, temas no Estúdio e a IA na bolinha da barra de baixo. " +
    "Se der pra resolver com passos no app, diga os passos certinhos. Use o resultado do teste do app, se tiver. " +
    "Se for pagamento, comprar ou renovar key, key vencida ou bloqueada, trocar de aparelho, reembolso ou algo que só a staff decide, diga que a staff já recebeu e vai responder aqui. " +
    "Nunca peça token, senha, pix, e-mail ou dados pessoais. Nunca prometa o que o app não faz e não invente funções. " +
    "Termine sempre com: Se não resolveu, é só responder aqui que a staff vê.";
  let ctx = "Conversa até agora:\n" + hist.map((h) => (h.de === "user" ? "Cliente: " : (h.autor === IA_ATENDENTE ? "Você: " : "Staff: ")) + clean(h.texto, 600)).join("\n");
  if (diag && now - diag.t < 2 * 86400000) ctx += "\n\nResultado do teste do app (ok=true está certo): " + clean(diag.dados, 1500);
  ctx += "\n\nResponda a última mensagem do cliente.";
  const msgs = [{ role: "user", content: ctx }];
  let r = "";
  if (env.GEMINI_API_KEY) { try { r = await pensarGemini(env, "gemini-lite", env.IA_MODELO_GEMINI_LITE || "gemini-flash-lite-latest", sistema, msgs, "", 10000); } catch (e) {} }
  if (!r && env.GROQ_API_KEY) { try { r = await pensarGroq(env, "groq-leve", env.IA_MODELO_GROQ_LEVE || "openai/gpt-oss-20b", sistema, msgs, 9000); } catch (e) {} }
  if (!r && env.AI) { try { r = await pensarCloudflare(env, sistema, msgs, "", 15000); } catch (e) {} }
  r = clean(String(r || ""), 900).replace(/[*#`]/g, "").trim();
  if (!r) return;
  await env.DB.prepare("INSERT INTO msgs (t, key, dev, de, autor, texto) VALUES (?, ?, ?, 'staff', ?, ?)").bind(Date.now(), key, dev, IA_ATENDENTE, r).run();
}

async function pensarGemini(env, nome, modelo, sistema, msgs, img, ms) {
  const contents = msgs.map((m, i) => {
    const parts = [{ text: m.content }];
    if (img && i === msgs.length - 1) parts.push({ inlineData: { mimeType: "image/jpeg", data: img } });
    return { role: m.role === "assistant" ? "model" : "user", parts };
  });
  const fim = Date.now() + ms;
  for (let vez = 0; vez <= NIVEIS_GEMINI.length; vez++) {
    const n = geminiNivel[modelo] || 0;
    const nivel = NIVEIS_GEMINI[n];
    const generationConfig = { maxOutputTokens: 1024, temperature: 0.6, responseMimeType: "application/json" };
    if (nivel) generationConfig.thinkingConfig = { thinkingLevel: nivel };
    const resta = fim - Date.now();
    if (resta < 1500) return null;
    const r = await comPrazo(resta, (signal) => fetch("https://generativelanguage.googleapis.com/v1beta/models/" + encodeURIComponent(modelo) + ":generateContent", {
      method: "POST",
      headers: { "x-goog-api-key": env.GEMINI_API_KEY, "content-type": "application/json" },
      body: JSON.stringify({ systemInstruction: { parts: [{ text: sistema }] }, contents, generationConfig }),
      signal,
    }));
    if (r.status === 400 && nivel) {
      geminiNivel[modelo] = n + 1;
      console.log("ia " + nome + ": não aceitou pensar \"" + nivel + "\", tentando o próximo");
      continue;
    }
    if (!r.ok) return respostaRuim(nome, r);
    const d = await r.json();
    const parts = (d && d.candidates && d.candidates[0] && d.candidates[0].content && d.candidates[0].content.parts) || [];
    return parts.filter((p) => p && typeof p.text === "string" && !p.thought).map((p) => p.text).join("");
  }
  return null;
}

/** os modelos do Groq que não aceitam o modo JSON / o ajuste de raciocínio */
const groqSemAjuste = {};

async function pensarGroq(env, nome, modelo, sistema, msgs, ms) {
  const fim = Date.now() + ms;
  for (let vez = 0; vez < 2; vez++) {
    const ajuste = !groqSemAjuste[modelo];
    const corpo = { model: modelo, messages: [{ role: "system", content: sistema }].concat(msgs), max_tokens: 1024, temperature: 0.6 };
    if (ajuste) {
      corpo.response_format = { type: "json_object" };
      if (/gpt-oss/.test(modelo)) corpo.reasoning_effort = "low";
    }
    const resta = fim - Date.now();
    if (resta < 1500) return null;
    const r = await comPrazo(resta, (signal) => fetch("https://api.groq.com/openai/v1/chat/completions", {
      method: "POST",
      headers: { authorization: "Bearer " + env.GROQ_API_KEY, "content-type": "application/json" },
      body: JSON.stringify(corpo),
      signal,
    }));
    if (r.status === 400 && ajuste) { groqSemAjuste[modelo] = true; console.log("ia " + nome + ": sem o modo JSON, tentando de novo"); continue; }
    if (!r.ok) return respostaRuim(nome, r);
    const d = await r.json();
    const v = d && d.choices && d.choices[0] && d.choices[0].message ? d.choices[0].message.content : "";
    return typeof v === "string" ? v : "";
  }
  return null;
}

/** IA paga (Claude), só se o dono colocar a chave ANTHROPIC_API_KEY */
async function pensarClaude(env, sistema, msgs, img, ms) {
  const m = msgs.map((x) => ({ role: x.role, content: x.content }));
  if (img) {
    const u = m[m.length - 1];
    u.content = [{ type: "image", source: { type: "base64", media_type: "image/jpeg", data: img } }, { type: "text", text: u.content }];
  }
  const r = await comPrazo(ms, (signal) => fetch("https://api.anthropic.com/v1/messages", {
    method: "POST",
    headers: { "x-api-key": env.ANTHROPIC_API_KEY, "anthropic-version": "2023-06-01", "content-type": "application/json" },
    body: JSON.stringify({ model: env.IA_MODELO || "claude-haiku-5-5", max_tokens: 600, system: sistema, messages: m }),
    signal,
  }));
  if (!r.ok) return respostaRuim("claude", r);
  const d = await r.json();
  return (d.content || []).filter((x) => x && x.type === "text").map((x) => x.text).join("");
}

/** espera uma promessa no máximo [ms] (o AI.run do Cloudflare não tem como cancelar) */
function noMaximo(ms, p) {
  let t;
  return Promise.race([p, new Promise((_, n) => { t = setTimeout(() => n(new Error("demorou")), ms); })]).finally(() => clearTimeout(t));
}

/** IA grátis do próprio Cloudflare (reserva: tem cota pequena por dia) */
async function pensarCloudflare(env, sistema, msgs, img, ms) {
  const textoDe = (out) => {
    const v = out && (out.response !== undefined ? out.response : out.choices && out.choices[0] && out.choices[0].message ? out.choices[0].message.content : "");
    return typeof v === "string" ? v : JSON.stringify(v || "");
  };
  const fim = Date.now() + ms;
  const resta = () => Math.max(1000, fim - Date.now());
  const modelo = env.IA_MODELO_CF || "@cf/google/gemma-4-26b-a4b-it";
  const m = msgs.map((x) => ({ role: x.role, content: x.content }));
  const ultimo = m[m.length - 1];
  const textoUltimo = ultimo.content;
  if (img) ultimo.content = [{ type: "text", text: textoUltimo }, { type: "image_url", image_url: { url: "data:image/jpeg;base64," + img } }];
  const entrada = { messages: [{ role: "system", content: sistema }].concat(m), max_tokens: 600, chat_template_kwargs: { enable_thinking: false } };
  try {
    return textoDe(await noMaximo(resta(), env.AI.run(modelo, entrada)));
  } catch (e1) {
    if (e1 && e1.message === "demorou") throw e1;
    console.log("ia cloudflare tentativa 1", e1 && e1.message ? e1.message : String(e1));
    if (img) {
      // o modelo não aceitou a imagem: tenta o modelo de visão da Meta
      ultimo.content = textoUltimo;
      try { await env.AI.run("@cf/meta/llama-3.2-11b-vision-instruct", { prompt: "agree" }); } catch (e) {}
      return textoDe(await noMaximo(resta(), env.AI.run("@cf/meta/llama-3.2-11b-vision-instruct", {
        messages: [{ role: "system", content: sistema }].concat(m), image: "data:image/jpeg;base64," + img, max_tokens: 600,
      })));
    }
    delete entrada.chat_template_kwargs;
    return textoDe(await noMaximo(resta(), env.AI.run(modelo, entrada)));
  }
}

let vozCache = null;
// a voz do app: "NOCRY IA", criada na conta do dono (garota jovem, fofa e kawaii no jeito de falar).
// Voz criada na própria conta funciona no plano grátis (as da biblioteca não funcionam pelo app no grátis).
const VOZ_ANIME = { id: "hTAoRSUb0n9uEIyTmgsY", nome: "NOCRY IA" };

async function vozPadrao(env) {
  if (env.ELEVENLABS_VOZ) return env.ELEVENLABS_VOZ;
  if (vozCache && vozCache.id && Date.now() - vozCache.t < 12 * 3600 * 1000) return vozCache.id;
  const H = { "xi-api-key": env.ELEVENLABS_API_KEY };
  let id = null;
  try {
    await env.DB.prepare("CREATE TABLE IF NOT EXISTS ia_cfg (k TEXT PRIMARY KEY, v TEXT)").run();
    const salvo = await env.DB.prepare("SELECT v FROM ia_cfg WHERE k = 'voz_id'").first();
    if (salvo && salvo.v) id = salvo.v;
  } catch (e) {}
  if (id) { vozCache = { id, t: Date.now() }; return id; }
  // a Kurumin é a voz do app; só procura outra se ela não puder ser usada nessa conta
  if (!(vozCache && vozCache.falhou === VOZ_ANIME.id)) return VOZ_ANIME.id;
  // já está na conta?
  if (!id) {
    try {
      const r = await fetch("https://api.elevenlabs.io/v1/voices", { headers: H });
      if (r.ok) { const j = await r.json(); const v = (j.voices || []).find((x) => x.name === "NOCRY Anime"); if (v) id = v.voice_id; }
    } catch (e) {}
  }
  // procura na biblioteca uma voz de anime feminina fofa e coloca na conta
  if (!id) {
    let melhor = null, nota = -1;
    for (const busca of ["anime girl", "kawaii", "anime", "cute girl"]) {
      try {
        const q = new URLSearchParams({ page_size: "60", gender: "female", search: busca });
        const r = await fetch("https://api.elevenlabs.io/v1/shared-voices?" + q.toString(), { headers: H });
        if (!r.ok) continue;
        const j = await r.json();
        for (const v of (j.voices || [])) {
          if (v.free_users_allowed === false) continue;
          const txt = [v.name, v.description, v.descriptive, v.use_case, v.category].join(" ").toLowerCase();
          let n = 0;
          if (/anime|kawaii|waifu/.test(txt)) n += 8;
          if (/cute|sweet|girly|bubbly|childish|soft|adorable/.test(txt)) n += 4;
          if (String(v.age || "").toLowerCase() === "young") n += 3;
          if (String(v.language || "").toLowerCase() === "pt") n += 3;
          if (/old|deep|raspy|seductive|asmr|whisper/.test(txt)) n -= 6;
          n += Math.min(5, Math.log10(1 + Number(v.cloned_by_count || 0)));
          if (n > nota) { nota = n; melhor = v; }
        }
        if (nota >= 12) break;
      } catch (e) {}
    }
    if (melhor) {
      try {
        const r = await fetch("https://api.elevenlabs.io/v1/voices/add/" + encodeURIComponent(melhor.public_owner_id) + "/" + encodeURIComponent(melhor.voice_id), {
          method: "POST", headers: { ...H, "content-type": "application/json" }, body: JSON.stringify({ new_name: "NOCRY Anime" }),
        });
        if (r.ok) { const j = await r.json(); id = j.voice_id || null; }
      } catch (e) {}
    }
  }
  if (id) { try { await env.DB.prepare("INSERT INTO ia_cfg (k, v) VALUES ('voz_id', ?) ON CONFLICT (k) DO UPDATE SET v = excluded.v").bind(id).run(); } catch (e) {} }
  // sem conseguir a da biblioteca: uma voz feminina jovem padrão da ElevenLabs
  if (!id) id = "EXAVITQu4vr4xnSDxMaL";
  vozCache = { id, t: Date.now() };
  return id;
}

export default {
  async fetch(req, env, ctx) {
    CTX = ctx || null;
    try {
      const url = new URL(req.url);
      const path = url.pathname;
      const ip = req.headers.get("CF-Connecting-IP") || "?";
      const country = (req.cf && req.cf.country) || "";

      if (req.method === "GET" && path === "/health") {
        return json({ ok: true, db: !!env.DB, owner: ownerKey(env) !== "", sign: !!env.SIGN_KEY });
      }
      if (req.method === "GET" && path === "/site") {
        await init(env);
        return new Response(siteHtml(await lojaCfg(env)), {
          headers: {
            "content-type": "text/html; charset=utf-8",
            "cache-control": "public, max-age=300",
            "content-security-policy": "default-src 'none'; style-src 'unsafe-inline' https://fonts.googleapis.com; font-src https://fonts.gstatic.com; img-src data:; base-uri 'none'; form-action 'none'",
            "x-content-type-options": "nosniff",
            "referrer-policy": "no-referrer",
          },
        });
      }
      if (req.method === "GET" && (path === "/" || path === "/admin")) {
        return new Response(PANEL, {
          headers: {
            "content-type": "text/html; charset=utf-8",
            "cache-control": "no-store",
            "content-security-policy":
              "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline' https://fonts.googleapis.com; font-src https://fonts.gstatic.com; connect-src 'self'; img-src data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
            "x-content-type-options": "nosniff",
            "referrer-policy": "no-referrer",
          },
        });
      }

      await init(env);
      await revogacaoGeral(env);
      if (req.method === "POST" && path === "/v1/auth") return await authRoute(req, env, ip, country);
      if (req.method === "POST" && path === "/v1/ping") return await pingRoute(req, env, ip, country);
      if (req.method === "POST" && path === "/v1/x") return await extrasRoute(req, env, ip);
      if (req.method === "POST" && path.indexOf("/api/") === 0) return await apiRoute(req, env, ip, path.slice(5));
      return json({ ok: false, reason: "not_found" }, 404);
    } catch (e) {
      console.log("erro", e && e.message ? e.message : String(e));
      return json({ ok: false, reason: "server" }, 500);
    }
  },
};

// ---------------------------------------------------------------- painel
const PANEL = String.raw`<!doctype html>
<html lang="pt-BR">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="robots" content="noindex">
<meta name="theme-color" content="#05060B">
<title>Nocry · painel da staff</title>
<link rel="preconnect" href="https://fonts.googleapis.com">
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=Instrument+Sans:wght@400;500;600;700&family=Pixelify+Sans:wght@500;600;700&family=Red+Hat+Mono:wght@400;500;600&display=swap">
<style>
/* mesmo visual do app: fundo quase preto, degrade branco -> prata, cartao com borda em degrade,
   Pixelify Sans nos titulos, Instrument Sans no texto, tudo em maiusculo */
:root{
  --bg:#05060B;--bg2:#080A12;--card:#0B0D17;--card2:#10131F;--card3:#161A29;
  --line:#1B1F2E;--line2:#272C3F;
  --text:#F2F3F8;--mut:#9195A9;--mut2:#5D6177;
  --c1:#FFFFFF;--c2:#A8ADBF;
  --ok:#3DDC84;--okbg:rgba(61,220,132,.10);--okln:rgba(61,220,132,.28);
  --warn:#F2B84B;--warnbg:rgba(242,184,75,.10);--warnln:rgba(242,184,75,.28);
  --bad:#FF5A75;--badbg:rgba(255,90,117,.10);--badln:rgba(255,90,117,.30);
  --info:#86ACFF;--infobg:rgba(134,172,255,.10);--infoln:rgba(134,172,255,.28);
  --roxo:#BDA3FF;--roxobg:rgba(189,163,255,.10);--roxoln:rgba(189,163,255,.28);
  --disp:'Pixelify Sans',ui-monospace,Menlo,monospace;
  --body:'Instrument Sans',system-ui,-apple-system,'Segoe UI',Roboto,sans-serif;
  --mono:'Red Hat Mono',ui-monospace,Menlo,Consolas,monospace;
  --r:11px;
}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
html{background:var(--bg)}
body{margin:0;min-height:100vh;color:var(--text);font:500 12.5px/1.45 var(--body);letter-spacing:.035em;text-transform:uppercase;
  background:radial-gradient(1000px 520px at 50% -14%,rgba(255,255,255,.075),transparent 62%),var(--bg);-webkit-font-smoothing:antialiased}
button{font:inherit;color:inherit}
svg{flex:none;display:block}
.wrap{max-width:900px;margin:0 auto;padding:0 16px calc(100px + env(safe-area-inset-bottom))}
.row{display:flex;align-items:center;gap:8px;min-width:0}
.grow{flex:1;min-width:0}
.mono{font-family:var(--mono);text-transform:none;letter-spacing:.02em}
.ell{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}

/* topo */
.top{position:sticky;top:0;z-index:5;display:flex;align-items:center;gap:10px;padding:14px 0 14px;
  background:linear-gradient(var(--bg) 72%,rgba(5,6,11,0))}
.mark{flex:none;width:34px;height:34px;border-radius:10px;display:grid;place-items:center;font:700 18px var(--disp);color:#07080D;
  background:linear-gradient(135deg,var(--c1),var(--c2));box-shadow:0 0 20px -4px rgba(255,255,255,.4),inset 0 1px 0 rgba(255,255,255,.8)}
.brand{font:700 18px/1 var(--disp);letter-spacing:.16em;background:linear-gradient(90deg,var(--c1),var(--c2));-webkit-background-clip:text;background-clip:text;color:transparent}
.brandsub{font:600 9px var(--body);letter-spacing:.22em;color:var(--mut);margin-top:4px}
.quem{max-width:44vw}

/* navegacao de baixo */
.nav{position:fixed;left:0;right:0;bottom:0;z-index:6;padding:8px 10px calc(8px + env(safe-area-inset-bottom));
  background:rgba(6,7,12,.88);backdrop-filter:blur(16px);-webkit-backdrop-filter:blur(16px);border-top:1px solid var(--line)}
.nav .in{max-width:600px;margin:0 auto;display:flex;gap:4px}
.nav button{flex:1;min-width:0;display:flex;flex-direction:column;align-items:center;gap:4px;padding:7px 0 6px;border:0;background:none;color:var(--mut2);
  font:700 8.5px var(--body);letter-spacing:.14em;border-radius:12px;cursor:pointer;transition:color .15s,background .15s}
.nav button.on{color:var(--c1);background:rgba(255,255,255,.055)}
.nav button.on svg{filter:drop-shadow(0 0 6px rgba(255,255,255,.55))}
.ni{position:relative}
.nb{position:absolute;top:-5px;right:-11px;min-width:16px;height:16px;padding:0 4px;border-radius:8px;background:var(--ok);color:#04130A;
  font:700 9px/16px var(--body);letter-spacing:0;text-align:center;box-shadow:0 0 10px rgba(61,220,132,.6)}

/* titulos */
.h1{font:700 21px var(--disp);letter-spacing:.09em;margin:4px 2px 0}
.lead{color:var(--mut);font-size:10.5px;letter-spacing:.07em;margin:5px 2px 0;line-height:1.5}
.sec{display:flex;align-items:center;gap:8px;margin:24px 2px 0;font:700 9.5px var(--body);letter-spacing:.22em;color:var(--mut)}
.sec::after{content:"";flex:1;height:1px;background:linear-gradient(90deg,var(--line2),transparent)}
.sec b{color:var(--c1)}

/* cartoes */
.card{position:relative;border-radius:var(--r);padding:14px;margin-top:10px;
  background:linear-gradient(160deg,var(--card2),var(--card)) padding-box,
    linear-gradient(140deg,rgba(255,255,255,.30),rgba(255,255,255,.05) 42%,rgba(255,255,255,.15)) border-box;
  border:1px solid transparent;box-shadow:0 14px 30px -20px rgba(0,0,0,.9)}
.grid{display:grid;gap:0 10px}
@media(min-width:760px){.grid{grid-template-columns:1fr 1fr}}
.hero{padding:16px;overflow:hidden}
.hero::before{content:"";position:absolute;right:-60px;top:-80px;width:220px;height:220px;border-radius:50%;
  background:radial-gradient(circle,rgba(61,220,132,.16),transparent 65%)}
.lbl{font:700 9.5px var(--body);letter-spacing:.2em;color:var(--mut)}
.big{font:700 40px/1.05 var(--disp);letter-spacing:.04em;margin-top:4px}
.big small{font:700 12px var(--body);letter-spacing:.16em;color:var(--mut);margin-left:6px}

.stats{display:grid;grid-template-columns:repeat(2,1fr);gap:8px;margin-top:8px}
@media(min-width:640px){.stats{grid-template-columns:repeat(4,1fr)}}
.stat{position:relative;border-radius:var(--r);padding:12px;background:var(--card);border:1px solid var(--line)}
.stat .n{font:700 22px/1.1 var(--disp);letter-spacing:.04em}
.stat .l{font:700 8.5px var(--body);letter-spacing:.16em;color:var(--mut);margin-top:5px;line-height:1.35;padding-right:18px}
.stat svg{position:absolute;right:11px;top:12px;color:var(--mut2)}
.stat .l2{font:700 8px var(--body);letter-spacing:.16em;color:var(--mut2);margin-top:2px}
.stat.ok{border-color:var(--okln)} .stat.ok .n,.stat.ok svg{color:var(--ok)}
.stat.bad{border-color:var(--badln)} .stat.bad .n,.stat.bad svg{color:var(--bad)}
.stat.info{border-color:var(--infoln)} .stat.info .n,.stat.info svg{color:var(--info)}
.stat.warn{border-color:var(--warnln)} .stat.warn .n,.stat.warn svg{color:var(--warn)}
.stat.roxo{border-color:var(--roxoln)} .stat.roxo .n,.stat.roxo svg{color:var(--roxo)}

/* chips */
.chips{display:flex;flex-wrap:wrap;gap:6px;margin-top:12px}
.chip{display:inline-flex;align-items:center;gap:5px;height:22px;padding:0 9px;border-radius:999px;font:700 9px var(--body);letter-spacing:.12em;
  background:var(--card3);color:var(--mut);border:1px solid var(--line2);white-space:nowrap;max-width:100%}
.chip .dot{width:6px;height:6px;border-radius:50%;background:currentColor;flex:none}
.chip.ok{background:var(--okbg);color:var(--ok);border-color:var(--okln)}
.chip.warn{background:var(--warnbg);color:var(--warn);border-color:var(--warnln)}
.chip.bad{background:var(--badbg);color:var(--bad);border-color:var(--badln)}
.chip.info{background:var(--infobg);color:var(--info);border-color:var(--infoln)}
.chip.roxo{background:var(--roxobg);color:var(--roxo);border-color:var(--roxoln)}
.chip .x{border:0;background:none;padding:0 0 0 2px;cursor:pointer;color:inherit;display:grid;place-items:center}

/* filtros */
.pills{display:flex;gap:6px;overflow-x:auto;margin:14px -16px 0;padding:2px 16px;scrollbar-width:none}
.pills::-webkit-scrollbar{display:none}
.pill{flex:none;height:32px;padding:0 13px;border-radius:999px;border:1px solid var(--line2);background:var(--card);color:var(--mut);
  font:700 9.5px var(--body);letter-spacing:.15em;cursor:pointer;display:inline-flex;align-items:center;gap:6px}
.pill i{font-style:normal;color:var(--mut2)}
.pill.on{background:linear-gradient(135deg,var(--c1),var(--c2));color:#07080D;border-color:transparent}
.pill.on i{color:#3A3D48}

/* botoes */
.btn{display:inline-flex;align-items:center;justify-content:center;gap:6px;height:34px;padding:0 12px;border-radius:9px;border:1px solid var(--line2);
  background:var(--card3);color:var(--text);font:700 9.5px var(--body);letter-spacing:.14em;cursor:pointer;transition:transform .08s,border-color .15s,opacity .15s}
.btn:hover{border-color:#3B415A}
.btn:active{transform:scale(.97)}
.btn[disabled]{opacity:.5;pointer-events:none}
.btn.p{background:linear-gradient(135deg,var(--c1),var(--c2));border-color:transparent;color:#07080D;box-shadow:0 8px 22px -10px rgba(255,255,255,.5)}
.btn.d{background:var(--badbg);border-color:var(--badln);color:#FF8EA0}
.btn.g{background:none;border-color:transparent;color:var(--mut)}
.btn.big{height:46px;width:100%;font-size:11px;border-radius:11px}
.btn.ic{width:34px;padding:0}
.acts{display:flex;flex-wrap:wrap;gap:6px;margin-top:12px}
.acts.end{justify-content:flex-end}
.acts.linha{flex-wrap:nowrap}
.btn.f{flex:1;min-width:0;padding:0 8px;letter-spacing:.1em}
.btn.on{border-color:#C7CBD8;background:var(--card2)}
.keycp{display:inline-flex;align-items:center;gap:6px;max-width:100%;margin-top:3px;padding:0;border:0;background:none;color:var(--mut2);cursor:pointer;text-align:left}
.keycp .keytxt{margin:0}
.keycp:hover{color:var(--c1)}
.pills.solto{flex-wrap:wrap;overflow:visible;margin:0;padding:0}

/* campos */
.field{margin-top:14px}
.field>label{display:block;font:700 9px var(--body);letter-spacing:.2em;color:var(--mut);margin:0 0 7px 2px}
input{width:100%;height:42px;border-radius:10px;border:1px solid var(--line2);background:var(--bg2);color:var(--text);padding:0 12px;
  font:500 12.5px var(--body);letter-spacing:.05em;text-transform:uppercase;transition:border-color .15s,box-shadow .15s}
input:focus{outline:none;border-color:#C7CBD8;box-shadow:0 0 0 3px rgba(255,255,255,.06)}
input::placeholder{color:var(--mut2)}
input[type=password]{font-family:var(--mono);text-transform:none}
.search{position:relative;margin-top:12px}
.search svg{position:absolute;left:13px;top:13px;color:var(--mut2)}
.search input{padding-left:38px}
.step{display:flex;gap:6px}
.step .btn{width:42px;height:42px;padding:0;font-size:17px;letter-spacing:0}
.step input{text-align:center;font-weight:700}
.seg{display:flex;gap:4px;padding:4px;border-radius:12px;background:var(--bg2);border:1px solid var(--line2)}
.seg button{flex:1;height:34px;border:0;border-radius:9px;background:none;color:var(--mut);font:700 9.5px var(--body);letter-spacing:.15em;cursor:pointer}
.seg button.on{background:linear-gradient(135deg,var(--c1),var(--c2));color:#07080D}

/* pessoa */
.pess{display:flex;gap:12px;align-items:flex-start}
.av{position:relative;flex:none;width:42px;height:42px;border-radius:13px;display:grid;place-items:center;font:700 15px var(--disp);letter-spacing:.04em;color:#07080D;
  background:linear-gradient(135deg,var(--c1),var(--c2));box-shadow:inset 0 1px 0 rgba(255,255,255,.8)}
.av.s{width:34px;height:34px;border-radius:10px;font-size:12px}
.av .st{position:absolute;right:-3px;bottom:-3px;width:13px;height:13px;border-radius:50%;border:2.5px solid var(--card);background:var(--mut2)}
.av .st.on{background:var(--ok);box-shadow:0 0 10px var(--ok)}
.av .st.bg{background:var(--warn)}
.nome{font:700 13px var(--body);letter-spacing:.07em}
.meta{color:var(--mut);font-size:10px;letter-spacing:.07em;margin-top:2px}
.keytxt{font:600 11.5px var(--mono);color:var(--c2);word-break:break-all;letter-spacing:.05em;margin-top:3px}

.info{display:grid;grid-template-columns:repeat(2,1fr);gap:6px;margin-top:12px}
@media(min-width:520px){.info{grid-template-columns:repeat(4,1fr)}}
.grid .info{grid-template-columns:repeat(2,1fr)}
.info div{background:var(--bg2);border:1px solid var(--line);border-radius:9px;padding:8px 10px;min-width:0}
.info small{display:block;font:700 8px var(--body);letter-spacing:.2em;color:var(--mut2)}
.info span{display:block;font:700 11px var(--body);letter-spacing:.05em;margin-top:2px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.info span.ok{color:var(--ok)}

/* aparelhos */
.devs{margin-top:12px;border-top:1px solid var(--line);padding-top:4px}
.dev{padding:10px 0;border-bottom:1px dashed var(--line)}
.dev:last-child{border-bottom:0}
.dev b{font-weight:700;letter-spacing:.06em}
.ds{width:8px;height:8px;border-radius:50%;background:var(--mut2);flex:none}
.ds.on{background:var(--ok);box-shadow:0 0 8px var(--ok)}

/* linha do tempo */
.dia{position:sticky;top:62px;z-index:2;display:flex;align-items:center;gap:8px;margin:18px 0 0;padding:6px 2px;
  font:700 9.5px var(--body);letter-spacing:.2em;color:var(--mut);background:linear-gradient(var(--bg) 70%,rgba(5,6,11,0))}
.dia b{color:var(--c1)}
.dia i{font-style:normal;margin-left:auto;color:var(--mut2)}
.ev{position:relative;display:flex;gap:12px;align-items:flex-start;padding:11px 12px;border-radius:var(--r);background:var(--card);border:1px solid var(--line);margin-top:6px}
.ev.click{cursor:pointer;transition:border-color .15s}
.ev.click:hover{border-color:var(--line2)}
.ic{flex:none;width:32px;height:32px;border-radius:10px;display:grid;place-items:center;background:var(--card3);color:var(--c2);border:1px solid var(--line2)}
.ic.ok{background:var(--okbg);color:var(--ok);border-color:var(--okln)}
.ic.warn{background:var(--warnbg);color:var(--warn);border-color:var(--warnln)}
.ic.bad{background:var(--badbg);color:var(--bad);border-color:var(--badln)}
.ic.info{background:var(--infobg);color:var(--info);border-color:var(--infoln)}
.ic.roxo{background:var(--roxobg);color:var(--roxo);border-color:var(--roxoln)}
.tt{font:700 11.5px var(--body);letter-spacing:.08em;display:flex;align-items:center;gap:6px;flex-wrap:wrap}
.dd{color:var(--c2);font-size:10px;letter-spacing:.08em;margin-top:2px;font-weight:600}
.sb{color:var(--mut);font-size:10px;letter-spacing:.07em;margin-top:2px}
.hr{flex:none;margin-left:auto;text-align:right;font:600 11.5px var(--mono);color:var(--c1);letter-spacing:.03em}
.hr small{display:block;font:700 8.5px var(--body);letter-spacing:.14em;color:var(--mut2);margin-top:3px}
.bar{height:4px;border-radius:4px;background:var(--line);margin-top:8px;overflow:hidden}
.bar i{display:block;height:100%;border-radius:4px;background:linear-gradient(90deg,var(--c2),var(--c1))}
.bar.ok i{background:linear-gradient(90deg,#1F9E5A,var(--ok))}

/* vazio / carregando */
.vazio{text-align:center;padding:30px 18px;color:var(--mut);font-size:10.5px;letter-spacing:.07em;line-height:1.6}
.vazio svg{margin:0 auto 10px;color:var(--mut2)}
.vazio b{display:block;color:var(--text);font:700 12px var(--body);letter-spacing:.12em;margin-bottom:4px}
.load{display:flex;align-items:center;justify-content:center;gap:10px;padding:34px;color:var(--mut);font:700 9.5px var(--body);letter-spacing:.2em}
.spin{width:16px;height:16px;border-radius:50%;border:2px solid var(--line2);border-top-color:var(--c1);animation:spin .8s linear infinite}
@keyframes spin{to{transform:rotate(360deg)}}
.pulse{position:relative;display:inline-block;width:7px;height:7px;border-radius:50%;background:var(--ok);flex:none}
.pulse::after{content:"";position:absolute;inset:-4px;border-radius:50%;border:2px solid var(--ok);opacity:0;animation:pulse 1.8s ease-out infinite}
@keyframes pulse{0%{transform:scale(.5);opacity:.9}100%{transform:scale(1.7);opacity:0}}

/* modal */
.ov{position:fixed;inset:0;z-index:20;background:rgba(2,3,6,.74);backdrop-filter:blur(6px);-webkit-backdrop-filter:blur(6px);
  display:flex;align-items:flex-end;justify-content:center;padding:12px;animation:fade .15s}
@media(min-width:640px){.ov{align-items:center}}
.modal{width:100%;max-width:440px;max-height:90vh;overflow:auto;border-radius:18px;padding:18px;
  background:linear-gradient(160deg,var(--card3),var(--card)) padding-box,
    linear-gradient(140deg,rgba(255,255,255,.38),rgba(255,255,255,.06) 50%,rgba(255,255,255,.2)) border-box;
  border:1px solid transparent;box-shadow:0 30px 60px -20px rgba(0,0,0,.9);animation:up .2s ease-out}
.modal h3{margin:0;font:700 15px var(--disp);letter-spacing:.09em}
.opc{display:flex;gap:12px;align-items:center;width:100%;padding:12px;margin-top:8px;border-radius:12px;border:1px solid var(--line2);background:var(--bg2);
  text-align:left;cursor:pointer;transition:border-color .15s}
.opc:hover{border-color:#3B415A}
.opc b{display:block;font:700 11px var(--body);letter-spacing:.1em}
.opc span{display:block;color:var(--mut);font-size:9.5px;letter-spacing:.07em;margin-top:2px}
.opc.d b{color:#FF8EA0}
@keyframes fade{from{opacity:0}}
@keyframes up{from{transform:translateY(14px);opacity:0}}

.toast{position:fixed;left:50%;bottom:calc(86px + env(safe-area-inset-bottom));z-index:30;transform:translateX(-50%);display:flex;align-items:center;gap:8px;
  padding:10px 16px;border-radius:999px;background:var(--card3);border:1px solid var(--line2);color:var(--text);white-space:nowrap;
  font:700 10px var(--body);letter-spacing:.15em;box-shadow:0 14px 34px -12px rgba(0,0,0,.9);animation:up .2s ease-out}
.toast svg{color:var(--ok)}
.toast.bad svg{color:var(--bad)}

/* entrar */
.login{min-height:100vh;display:flex;flex-direction:column;justify-content:center;max-width:400px;margin:0 auto;padding:24px 16px}
.login .mark{width:58px;height:58px;font-size:30px;border-radius:17px;margin:0 auto}
.login .brand{font-size:30px;text-align:center;margin-top:18px}
.login .brandsub{text-align:center;margin-top:8px}
.err{display:flex;gap:8px;align-items:center;margin-top:12px;color:var(--bad);font:700 10px var(--body);letter-spacing:.1em}
.foot{text-align:center;color:var(--mut2);font-size:9.5px;letter-spacing:.1em;margin-top:16px;line-height:1.6}
.made{display:flex;align-items:center;gap:8px;padding:9px 0;border-bottom:1px dashed var(--line)}
.made:last-child{border-bottom:0}
.resumo{margin-top:14px;padding:10px 12px;border-radius:10px;background:var(--bg2);border:1px dashed var(--line2);color:var(--c2);font-size:10px;letter-spacing:.08em;line-height:1.55}
</style>
</head>
<body>
<div id="app"></div>
<script>
(function () {
  "use strict";
  var KEY = "";
  try { KEY = sessionStorage.getItem("nk") || ""; } catch (e) {}
  var ONLINE = 150000;
  var S = {
    me: null, tab: "live", list: null, live: null, log: null, made: null, off: 0, err: "",
    hist: { tipo: "tudo", key: "", nome: "", items: null, mais: false, carregando: false, q: "", seq: 0 },
    kq: "", kf: "todas", open: {}, logf: "tudo",
    sup: null, conv: null, uso: null, evs: null, novoEv: { nome: "", data: "", hora: "20:00", valor: "", vagas: "", info: "" }
  };
  var NOVO = { role: "user", label: "", dias: "30", outro: "", dev: 1, qtd: 1 };
  try { var t0 = sessionStorage.getItem("ntab"); if (t0) S.tab = t0; } catch (e) {}
  var app = document.getElementById("app");

  // ------------------------------------------------------------ elementos
  var NS = "http://www.w3.org/2000/svg";
  var ICO = {
    live: "M2 12h4l3-8 4 16 3-8h6",
    hist: "M3 12a9 9 0 1 0 2.6-6.4M3 4v4.5h4.5M12 7.5V12l3 2",
    key: "M4 15a4 4 0 1 0 8 0a4 4 0 1 0-8 0M10.8 12.2L20 3M17 6l2.5 2.5M14.5 8.5l2 2",
    plus: "M12 5v14M5 12h14",
    list: "M9 6h11M9 12h11M9 18h11M4.5 6h.01M4.5 12h.01M4.5 18h.01",
    out: "M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4M16 17l5-5-5-5M21 12H9",
    login: "M15 3h4a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2h-4M10 17l5-5-5-5M15 12H3",
    search: "M4 11a7 7 0 1 0 14 0a7 7 0 1 0-14 0M20 20l-3.5-3.5",
    phone: "M9 2h6a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H9a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2zM11 18h2",
    shield: "M12 3l8 3v6c0 5-3.4 8.2-8 9-4.6-.8-8-4-8-9V6z",
    zap: "M13 2L4 14h7l-1 8 9-12h-7z",
    copy: "M11 9h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2h-8a2 2 0 0 1-2-2v-8a2 2 0 0 1 2-2zM5 15h-.5A1.5 1.5 0 0 1 3 13.5v-9A1.5 1.5 0 0 1 4.5 3h9A1.5 1.5 0 0 1 15 4.5V5",
    edit: "M12 20h9M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4z",
    ban: "M3 12a9 9 0 1 0 18 0a9 9 0 1 0-18 0M5.6 5.6l12.8 12.8",
    unlink: "M9 15l6-6M10 6l1-1a5 5 0 0 1 7.1 7.1l-1 1M14 18l-1 1A5 5 0 0 1 5.9 11.9l1-1",
    trash: "M3 6h18M8 6V4h8v2M6 6l1 14h10l1-14M10 11v5M14 11v5",
    x: "M18 6L6 18M6 6l12 12",
    down: "M12 3v12M7 10l5 5 5-5M5 21h14",
    power: "M12 2v10M18.4 6.6a9 9 0 1 1-12.8 0",
    check: "M20 6L9 17l-5-5",
    undo: "M9 14L4 9l5-5M4 9h11a5 5 0 0 1 0 10h-1",
    app: "M5 4h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2zM3 9h18",
    users: "M5 8a4 4 0 1 0 8 0a4 4 0 1 0-8 0M2 21a7 7 0 0 1 14 0M16 3.1a4 4 0 0 1 0 7.8M22 21a7 7 0 0 0-5-6.7",
    more: "M4 12a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0M10.5 12a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0M17 12a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0",
    dot: "M9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0",
    clock: "M3 12a9 9 0 1 0 18 0a9 9 0 1 0-18 0M12 7v5l3 2",
    chat: "M21 12a8 8 0 0 1-11.6 7.1L4 20.5l1.4-4.7A8 8 0 1 1 21 12z",
    star: "M12 3l2.7 5.6 6.1.9-4.4 4.3 1 6.1L12 17l-5.4 2.9 1-6.1-4.4-4.3 6.1-.9z",
    bell: "M6 16V11a6 6 0 1 1 12 0v5l2 2H4zM10 21h4",
    send: "M22 2L11 13M22 2l-7 20-4-9-9-4z",
    loja: "M5 8h14l-1.5 12h-11zM9 8V6a3 3 0 0 1 6 0v2"
  };
  function ico(n, s) {
    var v = document.createElementNS(NS, "svg");
    v.setAttribute("viewBox", "0 0 24 24");
    v.setAttribute("width", s || 18);
    v.setAttribute("height", s || 18);
    v.setAttribute("fill", "none");
    v.setAttribute("stroke", "currentColor");
    v.setAttribute("stroke-width", "1.8");
    v.setAttribute("stroke-linecap", "round");
    v.setAttribute("stroke-linejoin", "round");
    var p = document.createElementNS(NS, "path");
    p.setAttribute("d", ICO[n] || ICO.dot);
    v.appendChild(p);
    return v;
  }
  function add(e, kids) {
    if (kids == null) return;
    if (!Array.isArray(kids)) kids = [kids];
    kids.forEach(function (c) {
      if (c == null || c === false) return;
      if (Array.isArray(c)) return add(e, c);
      e.appendChild(typeof c === "string" || typeof c === "number" ? document.createTextNode(String(c)) : c);
    });
  }
  function h(tag, a, kids) {
    var e = document.createElement(tag);
    if (a) for (var k in a) {
      var v = a[k];
      if (v == null || v === false) continue;
      if (k === "class") e.className = v;
      else if (k === "text") e.textContent = v;
      else if (k === "value") e.value = v;
      else if (k.slice(0, 2) === "on") e.addEventListener(k.slice(2), v);
      else e.setAttribute(k, v === true ? "" : v);
    }
    add(e, kids);
    return e;
  }
  function chip(cor, ic, txt) {
    return h("span", { class: "chip " + (cor || "") }, [ic === "dot" ? h("span", { class: "dot" }) : ic ? ico(ic, 11) : null, txt]);
  }
  function sec(txt, n) { return h("div", { class: "sec" }, [txt, n != null ? h("b", { text: String(n) }) : null]); }
  function inf(rot, val, mono, cor) {
    return h("div", null, [h("small", { text: rot }), h("span", { class: (mono ? "mono " : "") + (cor || ""), text: val })]);
  }
  function stat(n, l, ic, sub, cor) { return h("div", { class: "stat" + (cor ? " " + cor : "") }, [ico(ic, 15), h("div", { class: "n", text: String(n == null ? 0 : n) }), h("div", { class: "l", text: l }), sub ? h("div", { class: "l2", text: sub }) : null]); }
  function carregando() { return h("div", { class: "load" }, [h("span", { class: "spin" }), "CARREGANDO"]); }
  function vazio(ic, t, s) { return h("div", { class: "card vazio" }, [ico(ic, 30), h("b", { text: t }), s]); }
  function campoBusca(ph, val, onIn) {
    var i = h("input", { placeholder: ph, value: val, autocomplete: "off", spellcheck: "false" });
    i.addEventListener("input", function () { onIn(i.value); });
    return h("div", { class: "search" }, [ico("search", 16), i]);
  }

  // ------------------------------------------------------------ servidor
  function api(op, body) {
    return fetch("/api/" + op, {
      method: "POST",
      headers: { "content-type": "application/json", "X-Key": KEY },
      body: JSON.stringify(body || {})
    }).then(function (r) {
      return r.json().catch(function () { return { ok: false, reason: "server" }; }).then(function (j) {
        if (!r.ok || j.ok === false) throw new Error(j.reason || ("http " + r.status));
        return j;
      });
    });
  }
  function motivo(r) {
    var m = { denied: "KEY NÃO AUTORIZADA", limit: "MUITAS TENTATIVAS · ESPERE 10 MIN", not_found: "NÃO ENCONTRADO", server: "ERRO NO SERVIDOR" };
    if (/fetch|network/i.test(String(r))) return "SEM CONEXÃO";
    return m[r] || String(r).toUpperCase();
  }
  function falha(e) {
    if (e && e.message === "denied") return sair(true);
    toast(motivo(e && e.message), true);
  }
  function toast(msg, ruim) {
    var old = document.querySelector(".toast");
    if (old) old.remove();
    var t = h("div", { class: "toast" + (ruim ? " bad" : "") }, [ico(ruim ? "ban" : "check", 14), msg]);
    document.body.appendChild(t);
    setTimeout(function () { t.remove(); }, 2000);
  }
  function copiar(s) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(s).then(function () { toast("COPIADO"); }, function () { window.prompt("Copie:", s); });
    } else window.prompt("Copie:", s);
  }

  // ------------------------------------------------------------ tempo
  function agora() { return Date.now() - S.off; }
  function pad(n) { return (n < 10 ? "0" : "") + n; }
  function hora(t) { var d = new Date(t); return pad(d.getHours()) + ":" + pad(d.getMinutes()); }
  var DIAS = ["DOMINGO", "SEGUNDA", "TERÇA", "QUARTA", "QUINTA", "SEXTA", "SÁBADO"];
  function diaKey(t) { var d = new Date(t); return d.getFullYear() + "-" + d.getMonth() + "-" + d.getDate(); }
  function diaNome(t) {
    var d = new Date(t), dm = pad(d.getDate()) + "/" + pad(d.getMonth() + 1);
    var hoje = agora();
    if (diaKey(t) === diaKey(hoje)) return ["HOJE", DIAS[d.getDay()] + " · " + dm];
    if (diaKey(t) === diaKey(hoje - 86400000)) return ["ONTEM", DIAS[d.getDay()] + " · " + dm];
    return [DIAS[d.getDay()], dm];
  }
  function data(t) {
    if (!t) return "—";
    var d = new Date(t);
    return pad(d.getDate()) + "/" + pad(d.getMonth() + 1) + "/" + String(d.getFullYear()).slice(2) + " " + hora(t);
  }
  function dur(ms, curto) {
    ms = Math.max(0, ms);
    var m = Math.floor(ms / 60000);
    if (m < 1) return "MENOS DE 1 MIN";
    if (m < 60) return m + " MIN";
    var hh = Math.floor(m / 60), mm = m % 60;
    if (hh < 24) return hh + " H" + (mm && !curto ? " " + mm + " MIN" : "");
    var dd = Math.floor(hh / 24);
    return dd + (dd === 1 ? " DIA" : " DIAS") + (hh % 24 && !curto && dd < 3 ? " " + (hh % 24) + " H" : "");
  }
  function ha(t) {
    if (!t) return "NUNCA";
    var ms = agora() - t;
    if (ms < 60000) return "AGORA";
    return "HÁ " + dur(ms, true);
  }
  function vence(k) {
    if (!k.exp) return "NUNCA";
    var ms = k.exp - agora();
    if (ms <= 0) return "VENCEU";
    return "EM " + dur(ms, true);
  }

  // ------------------------------------------------------------ pessoas
  function nome(r) {
    if (r.key === "OWNER") return "AUCEROLA";
    return (r.label && String(r.label).trim()) || "SEM NOME";
  }
  function iniciais(r) {
    var s = r.key === "OWNER" ? "AUCEROLA" : String(r.label || "").trim();
    if (!s) return String(r.key || "?").replace(/[^A-Z0-9]/gi, "").slice(-2) || "?";
    var p = s.split(/\s+/);
    return ((p[0][0] || "") + (p.length > 1 ? p[p.length - 1][0] : (p[0][1] || ""))).toUpperCase();
  }
  function avatar(r, st, pequeno) {
    return h("div", { class: "av" + (pequeno ? " s" : "") }, [iniciais(r), st != null ? h("span", { class: "st " + st }) : null]);
  }
  function aparelho(r) {
    var s = ((r.brand || "") + " " + (r.model || "")).trim();
    return s || "APARELHO " + String(r.dev || "").slice(0, 6).toUpperCase();
  }
  function gb(bytes) { if (!bytes) return ""; var g = bytes / 1073741824; return (g < 10 ? (Math.round(g * 10) / 10) : Math.round(g)) + " GB"; }
  function papel(role) {
    if (role === "owner") return chip("roxo", null, "DONO");
    if (role === "staff") return chip("info", null, "STAFF");
    return null;
  }
  function lerSt(s) { try { return JSON.parse(s || "{}") || {}; } catch (e) { return {}; } }
  var GAT = { dnd: "NÃO PERTURBE", bt: "BLUETOOTH", carga: "CARREGADOR", volume: "VOLUME" };
  function estado(stStr) {
    var s = lerSt(stStr), out = [];
    if (s.byp) {
      var p = ["BYPASS", GAT[s.gat] || String(s.gat || "").toUpperCase()];
      if (s.ff) p.push(s.ff === "max" ? "FF MAX" : "FF NORMAL");
      if (s.tipo) p.push(String(s.tipo).toUpperCase());
      out.push(chip("ok", "shield", p.filter(Boolean).join(" · ")));
    }
    if (s.apl) out.push(chip("warn", "check", "APLICADO NO JOGO"));
    if (s.comp) out.push(chip("roxo", "zap", "COMPETITIVO"));
    if (s.vol) out.push(chip("roxo", "zap", "TOQUE VIA VOLUME"));
    if (s.carga) out.push(chip("roxo", "zap", "TOQUE VIA CARREGADOR"));
    if (s.mc) out.push(chip("roxo", "zap", "MODO CARREGADOR"));
    if (s.otm) out.push(chip("roxo", "zap", "OTIMIZAÇÃO"));
    if (!out.length) out.push(chip("", null, "NADA LIGADO"));
    return out;
  }
  var EV = {
    bypass_on: ["shield", "ok", "LIGOU O BYPASS"],
    bypass_off: ["power", "", "DESLIGOU O BYPASS"],
    bypass_aplicou: ["check", "warn", "APLICOU O BYPASS NO JOGO"],
    bypass_restaurou: ["undo", "info", "RESTAUROU O JOGO"],
    modo_on: ["zap", "roxo", "LIGOU"],
    modo_off: ["power", "", "DESLIGOU"],
    recurso: ["down", "ok", "BAIXOU OS RECURSOS"]
  };
  function descreve(it) {
    if (it.tipo === "entrada") return { ic: "login", cor: "info", t: "ENTROU COM A KEY", d: "" };
    if (it.tipo === "sessao") return { ic: "app", cor: "", t: "USOU O APP", d: "" };
    var m = EV[it.kind] || ["dot", "", String(it.kind || "").toUpperCase()];
    var t = m[2], d = String(it.detail || "").toUpperCase();
    if ((it.kind === "modo_on" || it.kind === "modo_off") && d) { t = t + " " + d; d = ""; }
    return { ic: m[0], cor: m[1], t: t, d: d };
  }

  // ------------------------------------------------------------ modal
  function modal(titulo, sub, corpo, botoes) {
    var ov = h("div", { class: "ov" });
    function fecha() { ov.remove(); }
    ov.addEventListener("click", function (e) { if (e.target === ov) fecha(); });
    ov.appendChild(h("div", { class: "modal" }, [
      h("div", { class: "row" }, [h("h3", { class: "grow", text: titulo }), h("button", { class: "btn ic g", title: "Fechar", onclick: fecha }, [ico("x", 16)])]),
      sub ? h("div", { class: "lead", text: sub }) : null,
      corpo,
      botoes ? h("div", { class: "acts end", style: "margin-top:18px" }, botoes(fecha)) : null
    ]));
    document.body.appendChild(ov);
    return fecha;
  }
  function confirma(titulo, texto, rotulo, perigo, acao) {
    modal(titulo, texto, null, function (fecha) {
      return [
        h("button", { class: "btn g", text: "CANCELAR", onclick: fecha }),
        h("button", { class: "btn " + (perigo ? "d" : "p"), text: rotulo, onclick: function () { fecha(); acao(); } })
      ];
    });
  }
  function opc(ic, t, s, perigo, fn) {
    return h("button", { class: "opc" + (perigo ? " d" : ""), onclick: fn }, [
      h("span", { class: "ic" + (perigo ? " bad" : "") }, [ico(ic, 16)]),
      h("div", { class: "grow" }, [h("b", { text: t }), h("span", { text: s })])
    ]);
  }

  // ------------------------------------------------------------ carregar
  function carregaVivo() {
    return api("live").then(function (j) {
      S.live = j; S.off = Date.now() - j.now; ONLINE = j.online_ms || ONLINE;
      if (S.tab === "live") render(true); else atualizaNav();
    }).catch(falha);
  }
  function carregaLista() {
    return api("list").then(function (j) {
      S.list = j; S.me = j.me; S.off = Date.now() - j.now;
      if (S.tab === "keys" || S.tab === "new") render(true);
    }).catch(falha);
  }
  function carregaHist(mais) {
    var H = S.hist;
    if (mais && H.carregando) return;
    var pedido = { tipo: H.tipo };
    if (H.key) pedido.key = H.key;
    if (mais && H.items && H.items.length) pedido.antes = H.items[H.items.length - 1].t;
    else { H.items = null; H.mais = false; }
    H.carregando = true;
    var seq = ++H.seq;
    if (S.tab === "hist") render(true);
    api("history", pedido).then(function (j) {
      if (seq !== H.seq) return;
      H.carregando = false;
      H.items = (mais && H.items ? H.items : []).concat(j.items || []);
      H.mais = !!j.mais;
      if (S.tab === "hist") render(true);
    }).catch(function (e) { H.carregando = false; if (!H.items) H.items = []; falha(e); if (S.tab === "hist") render(true); });
  }
  function carregaLog() {
    return api("log").then(function (j) { S.log = j.log || []; if (S.tab === "log") render(true); }).catch(falha);
  }
  function verHist(key, n) {
    S.hist.key = key; S.hist.nome = n; S.hist.tipo = "tudo"; S.hist.q = "";
    irPara("hist", true);
  }

  // ------------------------------------------------------------ telas
  var TABS = [["live", "AO VIVO", "live"], ["hist", "HISTÓRICO", "hist"], ["keys", "KEYS", "key"], ["new", "CRIAR", "plus"], ["sup", "SUPORTE", "chat"], ["mais", "EXTRAS", "star"], ["loja", "LOJA", "loja"], ["log", "REGISTROS", "list"]];
  function irPara(t, recarregaHist) {
    if (t === "log" && S.me.role !== "owner") t = "live";
    S.tab = t;
    try { sessionStorage.setItem("ntab", t); } catch (e) {}
    window.scrollTo(0, 0);
    render();
    if (t === "live") carregaVivo();
    if (t === "keys" || t === "new") carregaLista();
    if (t === "hist" && (recarregaHist || !S.hist.items)) carregaHist(false);
    if (t === "log") carregaLog();
    if (t === "sup") carregaSup();
    if (t === "mais") { carregaUso(); carregaEv(); carregaSorteio(); }
    if (t === "loja") carregaLoja();
  }
  function topo() {
    var owner = S.me.role === "owner";
    return h("div", { class: "top" }, [
      h("div", { class: "mark", text: "N" }),
      h("div", { class: "grow" }, [h("div", { class: "brand", text: "NOCRY" }), h("div", { class: "brandsub", text: "PAINEL DA STAFF" })]),
      h("span", { class: "chip quem " + (owner ? "roxo" : "info") }, [h("span", { class: "dot" }), h("span", { class: "ell", text: (owner ? "DONO · " : "STAFF · ") + String(S.me.label || "").toUpperCase() })]),
      h("button", { class: "btn ic g", title: "Sair", onclick: function () { confirma("SAIR DO PAINEL?", "VOCÊ VAI PRECISAR COLAR A KEY DE NOVO PRA ENTRAR.", "SAIR", false, function () { sair(false); }); } }, [ico("out", 17)])
    ]);
  }
  var navEl = null;
  function nav() {
    var owner = S.me.role === "owner";
    var on = S.live ? (S.live.online || []).length : 0;
    navEl = h("div", { class: "nav" }, h("div", { class: "in" }, TABS.filter(function (t) { return owner || t[0] !== "log"; }).map(function (t) {
      return h("button", { class: S.tab === t[0] ? "on" : null, onclick: function () { irPara(t[0], t[0] === "hist"); } }, [
        h("span", { class: "ni" }, [ico(t[2], 19), t[0] === "live" && on ? h("b", { class: "nb", text: String(on) }) : t[0] === "sup" && supNovas() ? h("b", { class: "nb", style: "background:var(--warn)", text: String(supNovas()) }) : t[0] === "loja" && S.loja && S.loja.novos && S.loja.novos.length ? h("b", { class: "nb", style: "background:var(--warn)", text: String(S.loja.novos.length) }) : null]),
        t[1]
      ]);
    })));
    return navEl;
  }
  function atualizaNav() { var velho = navEl; if (velho && velho.parentNode) velho.parentNode.replaceChild(nav(), velho); }

  function render(manter) {
    if (!S.me) return;
    var y = window.scrollY;
    app.textContent = "";
    var wrap = h("div", { class: "wrap" });
    wrap.appendChild(topo());
    var t = S.tab;
    wrap.appendChild(t === "hist" ? historico() : t === "keys" ? keysView() : t === "new" ? criar() : t === "log" ? registros() : t === "sup" ? suporte() : t === "mais" ? extras() : t === "loja" ? loja() : vivo());
    app.appendChild(wrap);
    app.appendChild(nav());
    if (manter) window.scrollTo(0, y);
  }

  // ---- ao vivo
  function cardManutencao() {
    var on = !!S.me.manutencao, lig = !on;
    var botao = h("button", {
      class: "btn " + (on ? "p" : "d"),
      text: on ? "DESLIGAR" : "LIGAR MANUTENÇÃO",
      onclick: function () {
        confirma(
          lig ? "LIGAR MANUTENÇÃO?" : "DESLIGAR MANUTENÇÃO?",
          lig ? "TODOS MENOS VOCÊ FICAM TRAVADOS NO APP ATÉ VOCÊ DESLIGAR." : "TODO MUNDO VOLTA A USAR O APP NORMALMENTE.",
          lig ? "LIGAR" : "DESLIGAR", lig,
          function () {
            api("manutencao", { ativar: lig }).then(function (j) {
              S.me.manutencao = !!j.manutencao; toast(lig ? "MANUTENÇÃO LIGADA" : "MANUTENÇÃO DESLIGADA"); render();
            }).catch(falha);
          }
        );
      }
    });
    // marcar pra mais tarde: todo mundo vê no app "manutenção às HH:MM" e ela liga sozinha na hora
    var em = Number(S.me.manut_em) || 0;
    var hora = em ? new Date(em).toLocaleTimeString("pt-BR", { hour: "2-digit", minute: "2-digit" }) : "";
    function marcar(min) {
      api("manutencao", { agendar: min }).then(function (j) {
        S.me.manut_em = j.manut_em || 0; S.me.manutencao = !!j.manutencao;
        toast(min ? "MANUTENÇÃO MARCADA" : "MANUTENÇÃO DESMARCADA"); render();
      }).catch(falha);
    }
    var marcas = on ? null : h("div", { class: "row", style: "gap:8px;flex-wrap:wrap;margin-top:12px" }, em ? [
      h("div", { class: "lead", style: "flex:1;min-width:160px", text: "MARCADA PRA " + hora + " · o app avisa todo mundo" }),
      h("button", { class: "btn", text: "DESMARCAR", onclick: function () { marcar(0); } })
    ] : [
      h("div", { class: "lbl", style: "width:100%", text: "MARCAR PRA DAQUI A" }),
      h("button", { class: "btn", text: "30 MIN", onclick: function () { marcar(30); } }),
      h("button", { class: "btn", text: "1 HORA", onclick: function () { marcar(60); } }),
      h("button", { class: "btn", text: "2 HORAS", onclick: function () { marcar(120); } }),
      h("button", { class: "btn", text: "6 HORAS", onclick: function () { marcar(360); } })
    ]);
    return h("div", { class: "card", style: "border-color:" + (on ? "var(--badln)" : "var(--line2)") }, [
      h("div", { class: "row", style: "justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap" }, [
        h("div", { style: "min-width:0" }, [
          h("div", { class: "lbl", text: "MANUTENÇÃO" }),
          h("div", { class: "lead", style: "margin-top:4px", text: on ? "LIGADA · só você consegue usar o app agora" : "desligada · todo mundo consegue usar o app" })
        ]),
        botao
      ]),
      marcas
    ]);
  }
  function vivo() {
    var box = h("div");
    box.appendChild(h("div", { class: "h1", text: "AO VIVO" }));
    box.appendChild(h("div", { class: "lead row" }, [h("span", { class: "pulse" }), h("span", { text: "QUEM ESTÁ COM O APP ABERTO OU RODANDO AGORA · ATUALIZA SOZINHO A CADA 15 S" })]));
    if (S.me.role === "owner") { box.appendChild(cardManutencao()); box.appendChild(cardAviso()); }
    if (!S.live) { box.appendChild(carregando()); return box; }
    var L = S.live, on = L.online || [], st = L.stats || {};
    var fg = on.filter(function (s) { return s.fg; }).length;
    var byp = on.filter(function (s) { return lerSt(s.st).byp; }).length;
    box.appendChild(h("div", { class: "card hero" }, [
      h("div", { class: "lbl", text: "ONLINE AGORA" }),
      h("div", { class: "big" }, [String(on.length), h("small", { text: on.length === 1 ? "PESSOA" : "PESSOAS" })]),
      h("div", { class: "chips" }, [chip("ok", "dot", fg + " COM O APP NA TELA"), chip("warn", "dot", (on.length - fg) + " EM 2º PLANO"), chip("", "shield", byp + " COM BYPASS LIGADO")])
    ]));
    box.appendChild(h("div", { class: "stats" }, [
      stat(st.entradas, "ENTRADAS COM KEY", "login", "ÚLTIMAS 24 H", "info"),
      stat(st.aplicados, "BYPASS APLICADOS", "check", "ÚLTIMAS 24 H", "ok"),
      stat(st.pessoas, "APARELHOS QUE USARAM", "users", "ÚLTIMAS 24 H", "roxo"),
      stat(st.sessoes, "VEZES QUE ABRIRAM O APP", "app", "ÚLTIMAS 24 H", "warn")
    ]));
    box.appendChild(sec("ONLINE", on.length));
    if (!on.length) box.appendChild(vazio("live", "NINGUÉM ONLINE AGORA", "QUANDO ALGUÉM ABRIR O APP (VERSÃO 1.0.39 OU MAIS NOVA) APARECE AQUI NA HORA."));
    else box.appendChild(h("div", { class: "grid" }, on.map(cartaoVivo)));
    var vivos = {};
    on.forEach(function (s) { vivos[s.key + "|" + s.dev] = 1; });
    var rec = (L.recentes || []).filter(function (s) { return !vivos[s.key + "|" + s.dev]; });
    if (rec.length) {
      box.appendChild(sec("SAÍRAM NAS ÚLTIMAS 6 H", rec.length));
      box.appendChild(h("div", { class: "grid" }, rec.map(cartaoSaiu)));
    }
    return box;
  }
  function cartaoVivo(s) {
    var owner = S.me.role === "owner";
    return h("div", { class: "card" }, [
      h("div", { class: "pess" }, [
        avatar(s, s.fg ? "on" : "bg"),
        h("div", { class: "grow" }, [
          h("div", { class: "row" }, [h("span", { class: "nome ell", text: nome(s) }), papel(s.role), s.emu ? chip("bad", "x", "EMULADOR") : null, s.root ? chip("warn", "shield", "ROOT") : null]),
          h("div", { class: "meta", text: aparelho(s) + (s.android ? " · ANDROID " + s.android : "") + (s.app ? " · APP " + s.app : "") }),
          h("div", { class: "keytxt", text: s.key === "OWNER" ? "KEY DO DONO" : s.key })
        ]),
        chip(s.fg ? "ok" : "warn", "dot", s.fg ? "NA TELA" : "2º PLANO")
      ]),
      h("div", { class: "info" }, [
        inf("ENTROU ÀS", hora(s.start)),
        inf("ON FAZ", dur(agora() - s.start)),
        inf("ÚLTIMO SINAL", ha(s.last)),
        owner ? inf("IP", (s.ip || "?") + (s.country ? " · " + s.country : ""), true) : inf("ID", String(s.dev || "").slice(0, 10), true)
      ]),
      h("div", { class: "chips" }, estado(s.st)),
      h("div", { class: "acts" }, [h("button", { class: "btn", onclick: function () { verHist(s.key, nome(s)); } }, [ico("hist", 14), "VER HISTÓRICO"])])
    ]);
  }
  function cartaoSaiu(s) {
    return h("div", { class: "ev click", onclick: function () { verHist(s.key, nome(s)); } }, [
      avatar(s, "", true),
      h("div", { class: "grow" }, [
        h("div", { class: "tt" }, [h("span", { class: "ell", text: nome(s) }), papel(s.role)]),
        h("div", { class: "sb", text: aparelho(s) + " · FICOU " + dur(s.last - s.start) })
      ]),
      h("div", { class: "hr" }, [hora(s.start) + " → " + hora(s.last), h("small", { text: "SAIU " + ha(s.last) })])
    ]);
  }

  // ---- aviso do dono
  function cardAviso() {
    var a = S.me.aviso;
    var campo = h("input", { placeholder: "EX.: EVENTO SÁBADO 20H · VERSÃO NOVA CHEGANDO", maxlength: "300", value: "" });
    var enviar = h("button", { class: "btn p", onclick: function () {
      var txt = campo.value.trim();
      if (!txt) return toast("ESCREVA O AVISO", true);
      confirma("MANDAR AVISO?", "APARECE NO INÍCIO DO APP DE TODO MUNDO EM ATÉ 1 MINUTO.", "MANDAR", false, function () {
        api("aviso", { texto: txt }).then(function (j) { S.me.aviso = j.aviso; toast("AVISO NO AR"); render(true); }).catch(falha);
      });
    } }, [ico("send", 14), "MANDAR"]);
    var kids = [
      h("div", { class: "lbl", text: "AVISO PRA TODO MUNDO" }),
      h("div", { class: "lead", style: "margin-top:4px", text: a ? "NO AR AGORA:" : "NENHUM AVISO NO AR · ESCREVA E MANDE" })
    ];
    if (a) {
      kids.push(h("div", { class: "card", style: "margin-top:8px;text-transform:none;letter-spacing:.01em", text: a.texto }));
      kids.push(h("button", { class: "btn d", style: "margin-top:8px", onclick: function () {
        confirma("TIRAR O AVISO?", "A FAIXA SOME DO APP DE TODO MUNDO.", "TIRAR", true, function () {
          api("aviso", { apagar: true }).then(function (j) { S.me.aviso = j.aviso; toast("AVISO TIRADO"); render(true); }).catch(falha);
        });
      } }, [ico("trash", 14), "TIRAR AVISO"]));
    }
    kids.push(h("div", { class: "row", style: "margin-top:10px;gap:8px" }, [h("div", { class: "grow" }, [campo]), enviar]));
    return h("div", { class: "card", style: "border-color:" + (a ? "var(--warnln)" : "var(--line2)") }, kids);
  }

  // ---- suporte
  function supNovas() {
    var n = 0;
    (S.sup && S.sup.conversas || []).forEach(function (c) { n += c.novas || 0; });
    return n;
  }
  function carregaSup() {
    return api("sup_lista").then(function (j) { S.sup = j; if (S.tab === "sup") render(true); else atualizaNav(); }).catch(falha);
  }
  function abreConv(key, dev, titulo) {
    S.conv = { key: key, dev: dev, titulo: titulo, msgs: null, diag: null };
    render(true);
    api("sup_ver", { key: key, dev: dev }).then(function (j) { if (!S.conv) return; S.conv.msgs = j.msgs || []; S.conv.diag = j.diag; render(true); carregaSup(); }).catch(falha);
  }
  var DIAG_NOMES = { wifi: "WI-FI", depuracao: "DEPURAÇÃO SEM FIO", adb: "ADB", perm: "PERMISSÕES", acess: "ACESSIBILIDADE", notif: "NOTIFICAÇÕES", versao: "VERSÃO", erros: "ERROS", bateria: "ECONOMIA DE BATERIA", internet: "INTERNET" };
  function diagView(d) {
    var o = lerSt(d.dados), itens = o.itens || [];
    return h("div", { class: "card" }, [
      h("div", { class: "lbl", text: "ÚLTIMO TESTE DO APP · " + hora(d.t) + " · APP " + (d.app || "?") }),
      h("div", { class: "chips", style: "margin-top:8px" }, itens.map(function (i) {
        return chip(i.ok ? "ok" : "bad", i.ok ? "check" : "x", (DIAG_NOMES[i.id] || String(i.id).toUpperCase()) + (i.txt ? " · " + String(i.txt).toUpperCase() : ""));
      }))
    ]);
  }
  function suporte() {
    var box = h("div");
    if (S.conv) {
      var C = S.conv;
      box.appendChild(h("div", { class: "row", style: "gap:10px;margin-top:6px" }, [
        h("button", { class: "btn g", onclick: function () { S.conv = null; render(); carregaSup(); } }, [ico("undo", 14), "VOLTAR"]),
        h("div", { class: "h1 grow ell", style: "margin:0", text: C.titulo })
      ]));
      if (C.diag) box.appendChild(diagView(C.diag));
      if (!C.msgs) { box.appendChild(carregando()); return box; }
      if (!C.msgs.length) box.appendChild(vazio("chat", "SEM MENSAGENS", "SÓ O TESTE DO APP FOI MANDADO."));
      C.msgs.forEach(function (m) {
        var staff = m.de === "staff";
        box.appendChild(h("div", { class: "ev", style: staff ? "margin-left:34px;border-color:var(--infoln)" : "margin-right:34px" }, [
          h("div", { class: "grow" }, [
            h("div", { class: "sb", text: (staff ? "STAFF · " + String(m.autor || "").toUpperCase() : "PESSOA") + " · " + hora(m.t) }),
            h("div", { class: "tt", style: "text-transform:none;letter-spacing:.01em;white-space:pre-wrap", text: m.texto })
          ])
        ]));
      });
      var resp = h("input", { placeholder: "RESPONDER...", maxlength: "600" });
      var env = function () {
        var t = resp.value.trim();
        if (!t) return;
        api("sup_responder", { key: C.key, dev: C.dev, texto: t }).then(function (j) { C.msgs = j.msgs || []; render(true); toast("RESPOSTA ENVIADA"); }).catch(falha);
      };
      resp.addEventListener("keydown", function (e) { if (e.key === "Enter") env(); });
      box.appendChild(h("div", { class: "row", style: "margin-top:12px;gap:8px" }, [h("div", { class: "grow" }, [resp]), h("button", { class: "btn p", onclick: env }, [ico("send", 14), "ENVIAR"])]));
      return box;
    }
    box.appendChild(h("div", { class: "h1", text: "SUPORTE" }));
    box.appendChild(h("div", { class: "lead", text: "MENSAGENS DO \"FALAR COM A STAFF\" E O RESULTADO DO \"TESTAR MEU APP\"" }));
    box.appendChild(h("div", { class: "pills" }, [h("button", { class: "pill", onclick: function () { S.sup = null; render(true); carregaSup(); } }, [ico("undo", 13), "ATUALIZAR"])]));
    if (!S.sup) { box.appendChild(carregando()); return box; }
    var cv = S.sup.conversas || [], dg = S.sup.diags || [];
    box.appendChild(sec("CONVERSAS", cv.length));
    if (!cv.length) box.appendChild(vazio("chat", "NENHUMA MENSAGEM AINDA", "QUANDO ALGUÉM TOCAR EM \"FALAR COM A STAFF\" NO APP, APARECE AQUI."));
    cv.forEach(function (c) {
      var n = nome(c);
      box.appendChild(h("div", { class: "ev click", onclick: function () { abreConv(c.key, c.dev, n); } }, [
        h("span", { class: "ic " + (c.novas ? "warn" : "") }, [ico("chat", 16)]),
        h("div", { class: "grow" }, [
          h("div", { class: "tt" }, [h("span", { class: "ell", text: n }), papel(c.role), c.novas ? chip("warn", "dot", c.novas + " NOVA" + (c.novas > 1 ? "S" : "")) : null]),
          h("div", { class: "sb ell", style: "text-transform:none", text: c.ultima || "" })
        ]),
        h("div", { class: "hr" }, [hora(c.t), h("small", { text: ha(c.t) })])
      ]));
    });
    box.appendChild(sec("TESTES DO APP", dg.length));
    if (!dg.length) box.appendChild(vazio("check", "NENHUM TESTE AINDA", "QUANDO ALGUÉM TOCAR EM \"TESTAR MEU APP\", APARECE AQUI."));
    dg.forEach(function (d) {
      var o = lerSt(d.dados), it = o.itens || [], ruins = it.filter(function (i) { return !i.ok; });
      var n = nome(d);
      box.appendChild(h("div", { class: "ev click", onclick: function () { abreConv(d.key, d.dev, n); } }, [
        h("span", { class: "ic " + (ruins.length ? "bad" : "ok") }, [ico(ruins.length ? "x" : "check", 16)]),
        h("div", { class: "grow" }, [
          h("div", { class: "tt" }, [h("span", { class: "ell", text: n }), papel(d.role)]),
          h("div", { class: "sb", text: ruins.length ? ruins.map(function (i) { return DIAG_NOMES[i.id] || i.id; }).join(" · ") : "TUDO CERTO" })
        ]),
        h("div", { class: "hr" }, [hora(d.t), h("small", { text: ha(d.t) })])
      ]));
    });
    return box;
  }

  // ---- extras: uso e eventos
  function carregaUso() { return api("uso").then(function (j) { S.uso = j; if (S.tab === "mais") render(true); }).catch(falha); }
  function carregaSorteio() { return api("sorteio_ver").then(function (j) { S.sorteios = j.lista || []; if (S.tab === "mais") render(true); }).catch(falha); }
  function cardSorteio() {
    var box = h("div");
    box.appendChild(sec("SORTEIO AO VIVO"));
    var l = S.sorteios || [], at = l.filter(function (x) { return x.status === "aberto"; })[0];
    var c = h("div", { class: "card" });
    if (at) {
      var falta = Math.max(0, Math.round((at.fim - Date.now()) / 60000));
      c.appendChild(h("div", { class: "lbl", text: "VALENDO AGORA" }));
      c.appendChild(h("div", { class: "lead", style: "margin-top:4px", text: at.premio + (at.dias ? " · " + at.dias + " DIAS DE KEY" : "") + " · " + at.n + " PARTICIPANDO · GIRA SOZINHO EM " + falta + " MIN" }));
      c.appendChild(h("div", { class: "row", style: "gap:8px;margin-top:10px" }, [
        h("button", { class: "btn p", text: "GIRAR AGORA", onclick: function () {
          confirma("GIRAR A ROLETA?", "ELA GIRA NO APP DE TODO MUNDO E MOSTRA QUEM GANHOU.", "GIRAR", false, function () {
            api("sorteio_girar").then(function (j) { toast(j.ok ? "GANHOU: " + j.vencedor : j.reason === "ninguem" ? "NINGUÉM ENTROU · CANCELADO" : "NÃO DEU"); carregaSorteio(); }).catch(falha);
          });
        } }),
        h("button", { class: "btn d", text: "CANCELAR", onclick: function () { api("sorteio_cancelar").then(function () { toast("CANCELADO"); carregaSorteio(); }).catch(falha); } })
      ]));
    } else {
      var pr = h("input", { placeholder: "PRÊMIO (EX.: 30 DIAS DE KEY, R$ 20 NO PIX)", maxlength: "80" });
      var mi = h("input", { type: "number", value: "15", placeholder: "MINUTOS" });
      var di = h("input", { type: "number", value: "0", placeholder: "DIAS" });
      c.appendChild(h("div", { class: "lbl", text: "CRIAR SORTEIO · A GALERA ENTRA PELO APP E A ROLETA GIRA AO VIVO NA HORA" }));
      c.appendChild(h("div", { class: "field" }, [pr]));
      c.appendChild(h("div", { class: "row", style: "gap:8px;margin-top:8px" }, [
        h("div", { class: "grow field", style: "margin-top:0" }, [h("label", { text: "GIRA DAQUI A QUANTOS MINUTOS" }), mi]),
        h("div", { class: "grow field", style: "margin-top:0" }, [h("label", { text: "DIAS DE KEY PRO VENCEDOR (0 = NENHUM)" }), di])
      ]));
      c.appendChild(h("button", { class: "btn p", style: "margin-top:10px", text: "CRIAR SORTEIO", onclick: function () {
        api("sorteio_criar", { premio: pr.value, minutos: Number(mi.value), dias: Number(di.value) }).then(function (j) { toast(j.ok ? "SORTEIO CRIADO · JÁ APARECE NO APP" : "NÃO DEU: " + j.reason); carregaSorteio(); }).catch(falha);
      } }));
    }
    box.appendChild(c);
    l.filter(function (x) { return x.status !== "aberto"; }).slice(0, 5).forEach(function (x) {
      box.appendChild(h("div", { class: "card row", style: "justify-content:space-between;gap:10px" }, [
        h("span", { text: dataHora(x.t) + " · " + x.premio + " · " + x.n + " PARTICIPARAM" }),
        chip(x.status === "girado" ? "ok" : "bad", null, x.status === "girado" ? "GANHOU: " + x.vencedor : "CANCELADO")
      ]));
    });
    return box;
  }
  function carregaEv() { return api("ev_lista").then(function (j) { S.evs = j.eventos || []; if (S.tab === "mais") render(true); }).catch(falha); }
  function dataHora(t) { var d = new Date(t); return pad(d.getDate()) + "/" + pad(d.getMonth() + 1) + " " + hora(t); }
  // ---- loja: pedidos com comprovante, preços e pix, revendedores
  function carregaLoja() {
    var ps = [api("pedidos").then(function (j) { S.loja = j; }), api("loja_cfg").then(function (j) { if (!S.lojaEd) S.lojaCfg = j.cfg; })];
    if (S.me.role === "owner") ps.push(api("revenda_lista").then(function (j) { S.revs = j.lista || []; }));
    return Promise.all(ps).then(function () { if (S.tab === "loja") render(true); else atualizaNav(); }).catch(falha);
  }
  function brl(v) { return "R$ " + Number(v || 0).toFixed(2).replace(".", ","); }
  function cartaoPedido(p) {
    var motivo = h("input", { placeholder: "MOTIVO SE FOR RECUSAR (EX.: VALOR ERRADO)", maxlength: "160" });
    var img = p.img ? h("img", { src: "data:image/jpeg;base64," + p.img, alt: "comprovante", style: "width:100%;max-height:420px;object-fit:contain;border-radius:10px;margin-top:10px;background:#000;cursor:zoom-in" }) : null;
    if (img) img.onclick = function () { img.style.maxHeight = img.style.maxHeight === "none" ? "420px" : "none"; };
    return h("div", { class: "card" }, [
      h("div", { class: "row", style: "justify-content:space-between;gap:10px;flex-wrap:wrap" }, [
        h("div", null, [h("div", { class: "lbl", text: (p.label || p.key) + " · " + dataHora(p.t) }), h("div", { class: "lead", style: "margin-top:4px", text: p.nome + (p.vip ? " · VIP" : "") + " · " + brl(p.preco) })]),
        h("div", { class: "lead", text: ((p.brand || "") + " " + (p.model || "")).trim() })
      ]),
      img,
      h("div", { class: "field" }, [motivo]),
      h("div", { class: "row", style: "gap:8px;margin-top:10px" }, [
        h("button", { class: "btn p", text: "APROVAR", onclick: function () {
          confirma("APROVAR O PAGAMENTO?", "A KEY GANHA " + p.dias + " DIAS" + (p.vip ? " E O VIP" : "") + " NA HORA. CONFIRA SE O PIX CAIU NA SUA CONTA.", "APROVAR", false, function () {
            api("pedido_ok", { id: p.id }).then(function () { toast("APROVADO"); carregaLoja(); }).catch(falha);
          });
        } }),
        h("button", { class: "btn d", text: "RECUSAR", onclick: function () {
          api("pedido_nao", { id: p.id, motivo: motivo.value }).then(function () { toast("RECUSADO"); carregaLoja(); }).catch(falha);
        } })
      ])
    ]);
  }
  function loja() {
    var box = h("div"), owner = S.me.role === "owner";
    box.appendChild(h("div", { class: "h1", text: "LOJA" }));
    box.appendChild(h("div", { class: "lead", text: "A PESSOA PAGA PELO PIX E MANDA O COMPROVANTE NO APP · VOCÊ CONFERE E APROVA AQUI" }));
    if (!S.loja) { box.appendChild(carregando()); return box; }
    var L = S.loja;
    box.appendChild(h("div", { class: "stats" }, [
      stat((L.novos || []).length, "ESPERANDO APROVAR", "clock", "AGORA", "warn"),
      stat((L.mes || {}).n, "VENDAS APROVADAS", "check", "30 DIAS", "ok"),
      stat(brl((L.mes || {}).soma), "VENDIDO", "loja", "30 DIAS", "info")
    ]));
    box.appendChild(sec("ESPERANDO VOCÊ", (L.novos || []).length));
    if (!(L.novos || []).length) box.appendChild(vazio("check", "NENHUM PEDIDO NOVO", "QUANDO ALGUÉM MANDAR UM COMPROVANTE NO APP, APARECE AQUI."));
    else (L.novos || []).forEach(function (p) { box.appendChild(cartaoPedido(p)); });
    if ((L.feitos || []).length) {
      box.appendChild(sec("RESOLVIDOS", L.feitos.length));
      box.appendChild(h("div", { class: "card" }, L.feitos.map(function (p) {
        return h("div", { class: "row", style: "justify-content:space-between;gap:10px;padding:6px 0;border-bottom:1px solid var(--line)" }, [
          h("span", { text: dataHora(p.t2 || p.t) + " · " + p.nome + " · " + brl(p.preco) }),
          chip(p.status === "ok" ? "ok" : "bad", null, (p.status === "ok" ? "APROVADO" : "RECUSADO") + (p.por ? " · " + p.por : ""))
        ]);
      })));
    }
    if (!owner) return box;
    // preços e pix
    var C = S.lojaCfg || { planos: [], revenda: {} };
    S.lojaEd = S.lojaEd || null;
    box.appendChild(sec("PREÇOS E PIX"));
    var f = h("div", { class: "card" });
    var campo = function (rot, k, ph) {
      var i = h("input", { value: C[k] || "", placeholder: ph });
      i.addEventListener("input", function () { C[k] = i.value; S.lojaEd = 1; });
      return h("div", { class: "field" }, [h("label", { text: rot }), i]);
    };
    f.appendChild(campo("CHAVE PIX (SEM ELA A LOJA FICA FECHADA)", "pix", "E-MAIL, CPF, TELEFONE OU ALEATÓRIA"));
    f.appendChild(campo("NOME QUE APARECE NO PIX", "pix_nome", "EX.: SEU NOME"));
    f.appendChild(campo("CONTATO (APARECE NA LOJA E NO SITE)", "contato", "EX.: DISCORD DO NOCRY"));
    f.appendChild(h("div", { class: "lbl", style: "margin-top:14px", text: "PLANOS" }));
    (C.planos || []).forEach(function (p, i) {
      var nome = h("input", { value: p.nome, placeholder: "NOME" }), dias = h("input", { value: p.dias, type: "number", placeholder: "DIAS" });
      var preco = h("input", { value: p.preco, type: "number", step: "0.01", placeholder: "PREÇO" });
      var vip = h("input", { type: "checkbox" }); vip.checked = !!p.vip;
      nome.oninput = function () { p.nome = nome.value; S.lojaEd = 1; };
      dias.oninput = function () { p.dias = Number(dias.value); S.lojaEd = 1; };
      preco.oninput = function () { p.preco = Number(preco.value); S.lojaEd = 1; };
      vip.onchange = function () { p.vip = vip.checked; S.lojaEd = 1; };
      f.appendChild(h("div", { class: "row", style: "gap:8px;margin-top:8px;align-items:center;flex-wrap:wrap" }, [
        h("div", { class: "grow" }, [nome]), h("div", { style: "width:80px" }, [dias]), h("div", { style: "width:100px" }, [preco]),
        h("label", { class: "row", style: "gap:4px;align-items:center" }, [vip, "VIP"]),
        h("button", { class: "btn", text: "TIRAR", onclick: function () { C.planos.splice(i, 1); S.lojaEd = 1; render(true); } })
      ]));
    });
    f.appendChild(h("button", { class: "btn", style: "margin-top:10px", text: "+ PLANO", onclick: function () { C.planos.push({ id: "p" + Date.now().toString(36), nome: "30 dias", dias: 30, preco: 25, vip: false }); S.lojaEd = 1; render(true); } }));
    f.appendChild(h("div", { class: "lbl", style: "margin-top:16px", text: "CRÉDITOS QUE O REVENDEDOR GASTA POR KEY (0 = NÃO PODE)" }));
    C.revenda = C.revenda || {};
    f.appendChild(h("div", { class: "row", style: "gap:8px;margin-top:6px" }, ["7", "30", "90"].map(function (d) {
      var i = h("input", { value: C.revenda[d] || 0, type: "number" });
      i.oninput = function () { C.revenda[d] = Number(i.value); S.lojaEd = 1; };
      return h("div", { class: "grow field", style: "margin-top:0" }, [h("label", { text: d + " DIAS" }), i]);
    })));
    f.appendChild(h("button", { class: "btn p", style: "margin-top:14px", text: "SALVAR PREÇOS", onclick: function () {
      api("loja_cfg_salvar", { cfg: C }).then(function (j) { S.lojaCfg = j.cfg; S.lojaEd = null; toast("PREÇOS SALVOS"); render(true); }).catch(falha);
    } }));
    f.appendChild(h("div", { class: "lead", style: "margin-top:12px", text: "SITE COM OS PLANOS: " + location.origin + "/site" }));
    box.appendChild(f);
    // revendedores
    box.appendChild(sec("REVENDEDORES", (S.revs || []).length));
    var nk = h("input", { placeholder: "KEY DO REVENDEDOR" }), nn = h("input", { placeholder: "NOME DELE" }), nc = h("input", { type: "number", placeholder: "CRÉDITOS", value: "10" });
    box.appendChild(h("div", { class: "card" }, [
      h("div", { class: "lbl", text: "TORNAR UMA KEY REVENDEDORA (OU DAR MAIS CRÉDITOS)" }),
      h("div", { class: "row", style: "gap:8px;margin-top:8px;flex-wrap:wrap" }, [h("div", { class: "grow" }, [nk]), h("div", { class: "grow" }, [nn]), h("div", { style: "width:110px" }, [nc])]),
      h("button", { class: "btn p", style: "margin-top:10px", text: "SALVAR", onclick: function () {
        api("revenda_salvar", { key: nk.value, nome: nn.value, creditos: Number(nc.value) }).then(function () { toast("REVENDEDOR SALVO"); carregaLoja(); }).catch(falha);
      } })
    ]));
    (S.revs || []).forEach(function (r) {
      var mais = function (n) { return function () { api("revenda_salvar", { key: r.key, nome: r.nome, creditos: n }).then(function () { carregaLoja(); }).catch(falha); }; };
      box.appendChild(h("div", { class: "card row", style: "justify-content:space-between;gap:10px;flex-wrap:wrap;align-items:center" }, [
        h("div", null, [h("div", { class: "lbl", text: r.nome + " · " + r.key }), h("div", { class: "lead", style: "margin-top:4px", text: r.creditos + " CRÉDITOS · " + r.vendidas + " KEYS CRIADAS" })]),
        h("div", { class: "row", style: "gap:6px" }, [
          h("button", { class: "btn", text: "+10", onclick: mais(10) }), h("button", { class: "btn", text: "−10", onclick: mais(-10) }),
          h("button", { class: "btn d", text: "TIRAR", onclick: function () { confirma("TIRAR REVENDEDOR?", "ELE PERDE OS CRÉDITOS. AS KEYS QUE ELE JÁ CRIOU CONTINUAM VALENDO.", "TIRAR", true, function () {
            api("revenda_salvar", { key: r.key, remover: true }).then(function () { carregaLoja(); }).catch(falha);
          }); } })
        ])
      ]));
    });
    return box;
  }

  function extras() {
    var box = h("div"), owner = S.me.role === "owner";
    box.appendChild(h("div", { class: "h1", text: "EXTRAS" }));
    box.appendChild(h("div", { class: "lead", text: "QUANTA GENTE USA CADA COISA, OS EVENTOS E O SORTEIO" }));
    box.appendChild(cardSorteio());
    box.appendChild(sec("USO · ÚLTIMOS 7 DIAS"));
    if (!S.uso) box.appendChild(carregando());
    else {
      var u = S.uso.uso || {}, tot = u.total || 0;
      var pc = function (n) { return tot ? Math.round(100 * (n || 0) / tot) + "% DOS APARELHOS" : ""; };
      box.appendChild(h("div", { class: "stats" }, [
        stat(tot, "APARELHOS QUE ABRIRAM", "users", "7 DIAS", "info"),
        stat(u.comp, "MODO COMPETITIVO", "zap", pc(u.comp), "roxo"),
        stat(u.otm, "OTIMIZAÇÃO", "zap", pc(u.otm), "roxo"),
        stat(u.bot, "BOT DE FILA", "app", pc(u.bot), "ok"),
        stat(u.byp, "BYPASS", "shield", pc(u.byp), "warn"),
        stat(S.uso.amigos, "COM AMIGOS LIGADO", "users", "AGORA", "info"),
        stat(S.uso.inscritos, "INSCRIÇÕES EM EVENTOS", "star", "TOTAL", "ok"),
        stat(S.uso.suporte, "PEDIRAM SUPORTE", "chat", "7 DIAS", "warn")
      ]));
      var vs = S.uso.versoes || [];
      if (vs.length) box.appendChild(h("div", { class: "card" }, [h("div", { class: "lbl", text: "VERSÃO DO APP (APARELHOS)" }),
        h("div", { class: "chips", style: "margin-top:8px" }, vs.map(function (v) { return chip("", "app", "V" + (v.app || "?") + " · " + v.n); }))]));
    }
    box.appendChild(sec("EVENTOS", S.evs ? S.evs.length : null));
    if (owner) {
      var N = S.novoEv, c = h("div", { class: "card" });
      var campo = function (rot, k, ph, tipo) {
        var i = h("input", { value: N[k], placeholder: ph, type: tipo || "text" });
        i.addEventListener("input", function () { N[k] = i.value; });
        return h("div", { class: "field" }, [h("label", { text: rot }), i]);
      };
      c.appendChild(h("div", { class: "lbl", text: "CRIAR EVENTO" }));
      c.appendChild(campo("NOME", "nome", "EX.: X1 VALENDO PIX"));
      c.appendChild(h("div", { class: "row", style: "gap:10px" }, [h("div", { class: "grow" }, [campo("DIA", "data", "", "date")]), h("div", { class: "grow" }, [campo("HORA", "hora", "", "time")])]));
      c.appendChild(h("div", { class: "row", style: "gap:10px" }, [h("div", { class: "grow" }, [campo("VALOR / PRÊMIO", "valor", "EX.: R$ 50")]), h("div", { class: "grow" }, [campo("VAGAS (0 = SEM LIMITE)", "vagas", "0", "number")])]));
      c.appendChild(campo("DETALHES", "info", "REGRAS, LINK DO GRUPO..."));
      c.appendChild(h("button", { class: "btn p big", style: "margin-top:12px", onclick: function () {
        if (!N.nome.trim() || !N.data) return toast("PREENCHA NOME E DIA", true);
        var quando = new Date(N.data + "T" + (N.hora || "20:00")).getTime();
        if (!quando) return toast("DATA INVÁLIDA", true);
        api("ev_criar", { nome: N.nome, quando: quando, valor: N.valor, vagas: N.vagas, info: N.info }).then(function () {
          S.novoEv = { nome: "", data: "", hora: "20:00", valor: "", vagas: "", info: "" }; toast("EVENTO CRIADO"); carregaEv();
        }).catch(falha);
      } }, [ico("plus", 16), "CRIAR EVENTO"]));
      box.appendChild(c);
    }
    if (!S.evs) { box.appendChild(carregando()); return box; }
    if (!S.evs.length) box.appendChild(vazio("star", "NENHUM EVENTO", owner ? "CRIE UM AÍ EM CIMA. ELE APARECE NO APP DE TODO MUNDO." : "QUANDO O DONO CRIAR, APARECE AQUI."));
    S.evs.forEach(function (e) {
      var passou = e.quando < Date.now();
      var kids = [
        h("div", { class: "row", style: "justify-content:space-between;gap:8px" }, [
          h("div", { class: "grow" }, [h("div", { class: "tt", text: e.nome }), h("div", { class: "sb", text: dataHora(e.quando) + (e.valor ? " · " + e.valor : "") + " · " + e.lista.length + (e.vagas ? "/" + e.vagas : "") + " INSCRITOS" })]),
          chip(passou ? "" : "ok", "clock", passou ? "JÁ PASSOU" : "PRÓXIMO")
        ])
      ];
      if (e.info) kids.push(h("div", { class: "sb", style: "margin-top:6px;text-transform:none", text: e.info }));
      if (e.lista.length) kids.push(h("div", { class: "chips", style: "margin-top:8px" }, e.lista.map(function (i) { return chip("info", "users", String(i.nome).toUpperCase()); })));
      if (owner) kids.push(h("div", { class: "acts" }, [h("button", { class: "btn d", onclick: function () {
        confirma("APAGAR EVENTO?", "SOME DO APP E A LISTA DE INSCRITOS É APAGADA.", "APAGAR", true, function () { api("ev_apagar", { id: e.id }).then(function () { toast("EVENTO APAGADO"); carregaEv(); }).catch(falha); });
      } }, [ico("trash", 14), "APAGAR"])]));
      box.appendChild(h("div", { class: "card" }, kids));
    });
    return box;
  }

  // ---- historico
  var FILTROS = [["tudo", "TUDO"], ["entradas", "ENTRADAS"], ["bypass", "BYPASS"], ["modos", "MODOS"], ["sessoes", "USO DO APP"]];
  function historico() {
    var H = S.hist, box = h("div");
    box.appendChild(h("div", { class: "h1", text: "HISTÓRICO" }));
    box.appendChild(h("div", { class: "lead", text: "QUEM ENTROU, QUEM USOU O BYPASS E OS MODOS E QUANTO TEMPO FICOU NO APP · ÚLTIMOS 30 DIAS" }));
    box.appendChild(h("div", { class: "pills" }, FILTROS.map(function (f) {
      return h("button", { class: "pill" + (H.tipo === f[0] ? " on" : ""), text: f[1], onclick: function () { if (H.tipo === f[0]) return; H.tipo = f[0]; carregaHist(false); } });
    })));
    if (H.key) {
      box.appendChild(h("div", { class: "chips" }, [h("span", { class: "chip info" }, [ico("users", 11), "SÓ DE " + H.nome,
        h("button", { class: "x", title: "Tirar filtro", onclick: function () { H.key = ""; H.nome = ""; carregaHist(false); } }, [ico("x", 12)])])]));
    }
    box.appendChild(campoBusca("BUSCAR NOME, KEY OU APARELHO", H.q, function (v) { H.q = v; desenha(); }));
    var lista = h("div");
    box.appendChild(lista);
    function desenha() {
      lista.textContent = "";
      if (!H.items) { lista.appendChild(carregando()); return; }
      var qq = H.q.trim().toLowerCase();
      var its = H.items.filter(function (it) {
        if (!qq) return true;
        return [nome(it), it.key, it.brand, it.model, it.detail, descreve(it).t].join(" ").toLowerCase().indexOf(qq) >= 0;
      });
      if (!its.length) {
        lista.appendChild(vazio("hist", "NADA POR AQUI", H.items.length ? "NENHUM ITEM BATE COM A BUSCA." :
          "AINDA NÃO TEM REGISTRO DESSE TIPO. O HISTÓRICO DE BYPASS, MODOS E USO DO APP COMEÇA A ENCHER QUANDO O PESSOAL ATUALIZAR PRO APP 1.0.39."));
        return;
      }
      var cont = {};
      its.forEach(function (it) { var k = diaKey(it.t); cont[k] = (cont[k] || 0) + 1; });
      var ult = "";
      its.forEach(function (it) {
        var dk = diaKey(it.t);
        if (dk !== ult) {
          ult = dk;
          var dn = diaNome(it.t);
          lista.appendChild(h("div", { class: "dia" }, [h("b", { text: dn[0] }), dn[1], h("i", { text: cont[dk] + (cont[dk] === 1 ? " ITEM" : " ITENS") })]));
        }
        lista.appendChild(itemHist(it));
      });
      if (H.mais) {
        lista.appendChild(h("button", { class: "btn big", style: "margin-top:14px", disabled: H.carregando, onclick: function () { carregaHist(true); } },
          [H.carregando ? "CARREGANDO..." : "CARREGAR MAIS ANTIGOS"]));
      }
    }
    desenha();
    return box;
  }
  function itemHist(it) {
    var D = descreve(it), owner = S.me.role === "owner";
    var corpo = [h("div", { class: "tt" }, [D.t, papel(it.role)])];
    if (D.d) corpo.push(h("div", { class: "dd", text: D.d }));
    corpo.push(h("div", { class: "sb", text: nome(it) + " · " + aparelho(it) }));
    var dir = [hora(it.t)];
    if (it.tipo === "sessao") {
      var aindaOn = agora() - it.last < ONLINE;
      var ms = it.last - it.start;
      corpo.push(h("div", { class: "sb", text: "DAS " + hora(it.start) + " ATÉ " + (aindaOn ? "AGORA" : hora(it.last)) + (it.app ? " · APP " + it.app : "") }));
      corpo.push(h("div", { class: "bar" + (aindaOn ? " ok" : "") }, [h("i", { style: "width:" + Math.max(4, Math.min(100, ms / 36000)) + "%" })]));
      dir.push(h("small", { text: aindaOn ? "ON AGORA" : dur(ms, true) }));
    }
    if (owner && it.ip) corpo.push(h("div", { class: "sb mono", text: "IP " + it.ip + (it.country ? " · " + it.country : "") }));
    var clicavel = !S.hist.key;
    return h("div", { class: "ev" + (clicavel ? " click" : ""), onclick: clicavel ? function () { verHist(it.key, nome(it)); } : null }, [
      h("span", { class: "ic " + D.cor }, [ico(D.ic, 16)]),
      h("div", { class: "grow" }, corpo),
      h("div", { class: "hr" }, dir)
    ]);
  }

  // ---- keys
  function online(k) {
    var n = agora();
    return (k.devices || []).some(function (d) { return d.last_seen && n - d.last_seen < ONLINE; });
  }
  function situacao(k) {
    if (k.key === "OWNER") return "ativa";
    if (k.revoked) return "revogada";
    if (k.exp && k.exp < agora()) return "vencida";
    return "ativa";
  }
  function keysView() {
    var box = h("div");
    box.appendChild(h("div", { class: "h1", text: "KEYS" }));
    if (!S.list) { box.appendChild(carregando()); return box; }
    var ks = S.list.keys || [];
    var reais = ks.filter(function (k) { return k.key !== "OWNER"; });
    var conta = { todas: ks.length, online: 0, ativa: 0, vencida: 0, revogada: 0, nunca: 0 };
    ks.forEach(function (k) {
      if (online(k)) conta.online++;
      if (k.key !== "OWNER") conta[situacao(k)]++;
      if (!(k.devices || []).length) conta.nunca++;
    });
    var devsBloq = 0;
    ks.forEach(function (k) { (k.devices || []).forEach(function (d) { if (d.blocked) devsBloq++; }); });
    box.appendChild(h("div", { class: "stats" }, [
      stat(conta.todas, "KEYS NO TOTAL", "key"),
      stat(conta.ativa, "ATIVAS", "check", null, "ok"),
      stat(conta.revogada, "KEYS BLOQUEADAS", "ban", null, "bad"),
      stat(conta.online, "ONLINE AGORA", "live", devsBloq ? devsBloq + " APARELHOS BLOQUEADOS" : null, "info")
    ]));
    var F = [["todas", "TODAS"], ["online", "ONLINE"], ["ativa", "ATIVAS"], ["vencida", "VENCIDAS"], ["revogada", "BLOQUEADAS"], ["nunca", "NUNCA USADAS"]];
    box.appendChild(h("div", { class: "pills" }, F.map(function (f) {
      return h("button", { class: "pill" + (S.kf === f[0] ? " on" : ""), onclick: function () { S.kf = f[0]; render(true); } }, [f[1], h("i", { text: String(conta[f[0]]) })]);
    })));
    box.appendChild(campoBusca("BUSCAR KEY, NOME OU APARELHO", S.kq, function (v) { S.kq = v; desenha(); }));
    var lista = h("div", { class: "grid" });
    box.appendChild(lista);
    function desenha() {
      lista.textContent = "";
      var owner = S.me.role === "owner", qq = S.kq.trim().toLowerCase();
      var sel = ks.filter(function (k) {
        var f = S.kf;
        if (f === "online" && !online(k)) return false;
        if ((f === "ativa" || f === "vencida" || f === "revogada") && (k.key === "OWNER" || situacao(k) !== f)) return false;
        if (f === "nunca" && (k.devices || []).length) return false;
        if (!qq) return true;
        var hay = (k.key + " " + nome(k) + " " + (k.created_by || "") + " " + (k.devices || []).map(function (d) {
          return (d.brand || "") + " " + (d.model || "") + (owner ? " " + (d.ip || "") : "");
        }).join(" ")).toLowerCase();
        return hay.indexOf(qq) >= 0;
      });
      if (!sel.length) { lista.appendChild(vazio("key", "NENHUMA KEY", "MUDE O FILTRO OU A BUSCA.")); return; }
      sel.forEach(function (k) { lista.appendChild(keyCard(k)); });
    }
    desenha();
    return box;
  }
  function keyCard(k) {
    var owner = S.me.role === "owner", isO = k.key === "OWNER", devs = k.devices || [];
    var sit = situacao(k), cor = sit === "revogada" ? "bad" : sit === "vencida" ? "warn" : "ok";
    var ult = devs.reduce(function (m, d) { return Math.max(m, d.last_seen || 0); }, 0);
    var on = online(k), aberto = !!S.open[k.key];
    var c = h("div", { class: "card" }, [
      h("div", { class: "pess" }, [
        avatar(k, on ? "on" : ""),
        h("div", { class: "grow" }, [
          h("div", { class: "row" }, [h("span", { class: "nome ell", text: nome(k) }), papel(k.role)]),
          isO ? h("div", { class: "keytxt", text: "SUA KEY DE DONO (FICA ESCONDIDA)" }) :
            h("button", { class: "keycp", title: "Copiar key", onclick: function () { copiar(k.key); } }, [h("span", { class: "keytxt", text: k.key }), ico("copy", 13)])
        ]),
        isO ? null : chip(cor, "dot", sit === "revogada" ? "BLOQUEADA" : sit.toUpperCase())
      ]),
      h("div", { class: "info" }, [
        inf("AGORA", on ? "ONLINE" : "OFFLINE", false, on ? "ok" : ""),
        inf("VISTO", ult ? ha(ult) : "NUNCA USOU"),
        inf("APARELHOS", devs.length + " DE " + k.max_dev),
        inf("VENCE", isO ? "NUNCA" : vence(k))
      ]),
      isO ? null : h("div", { class: "meta", style: "margin-top:9px", text: "CRIADA " + data(k.created_at) + (k.created_by ? " POR " + String(k.created_by).toUpperCase() : "") + (k.exp ? " · VENCE " + data(k.exp) : "") }),
      h("div", { class: "acts linha" }, [
        h("button", { class: "btn f", onclick: function () { verHist(k.key, nome(k)); } }, [ico("hist", 14), "HISTÓRICO"]),
        h("button", { class: "btn f" + (aberto ? " on" : ""), onclick: function () { S.open[k.key] = !aberto; render(true); } }, [ico("phone", 14), "APARELHOS " + devs.length]),
        isO ? null : h("button", { class: "btn ic" + (k.revoked ? " on" : " d"), title: k.revoked ? "Desbloquear key" : "Bloquear key", onclick: function () {
          var bloq = !k.revoked;
          var go = function () { api("revoke", { key: k.key, revoked: bloq }).then(function () { toast(bloq ? "KEY BLOQUEADA" : "KEY DESBLOQUEADA"); carregaLista(); }).catch(falha); };
          if (bloq) confirma("BLOQUEAR A KEY?", nome(k) + " NÃO VAI MAIS CONSEGUIR USAR O APP · DESLOGA EM ATÉ 1 MIN", "BLOQUEAR", true, go); else go();
        } }, [ico(k.revoked ? "undo" : "ban", 15)]),
        isO ? null : h("button", { class: "btn ic", title: "Editar", onclick: function () { editar(k); } }, [ico("edit", 15)]),
        h("button", { class: "btn ic", title: "Mais", onclick: function () { mais(k); } }, [ico("more", 15)])
      ])
    ]);
    if (aberto) {
      var dl = h("div", { class: "devs" });
      if (!devs.length) dl.appendChild(h("div", { class: "meta", style: "padding:10px 0", text: "NENHUM APARELHO USOU ESSA KEY AINDA." }));
      devs.forEach(function (d) {
        var don = d.last_seen && agora() - d.last_seen < ONLINE;
        dl.appendChild(h("div", { class: "dev" }, [
          h("div", { class: "row" }, [h("span", { class: "ds" + (don ? " on" : "") }), h("b", { class: "grow ell", text: aparelho(d) }), d.emu ? chip("bad", "x", "EMULADOR") : null, d.root ? chip("warn", "shield", "ROOT") : null, d.blocked ? chip("bad", "ban", "BLOQUEADO") : null]),
          h("div", { class: "meta", text: "ANDROID " + (d.android || "?") + (d.sdk ? " (API " + d.sdk + ")" : "") + " · APP " + (d.app || "?") + (d.lang ? " · " + d.lang.toUpperCase() : "") }),
          (d.tela || d.ram || d.armaz) ? h("div", { class: "meta", text: [d.tela ? "TELA " + d.tela : null, d.ram ? gb(d.ram) + " RAM" : null, d.armaz ? gb(d.armaz) + " ARMAZ" : null].filter(Boolean).join(" · ") }) : null,
          (d.cpu || d.patch) ? h("div", { class: "meta", text: [d.cpu ? String(d.cpu).toUpperCase() : null, d.patch ? "PATCH " + d.patch : null].filter(Boolean).join(" · ") }) : null,
          d.fuso ? h("div", { class: "meta", text: "FUSO " + String(d.fuso).toUpperCase() }) : null,
          h("div", { class: "meta", text: (d.n || 0) + " ACESSOS · VISTO " + ha(d.last_seen) + " · DESDE " + data(d.first_seen) }),
          h("div", { class: "meta mono", text: (owner ? "IP " + (d.ip || "?") + (d.country ? " (" + d.country + ")" : "") + " · " : "") + "ID " + String(d.dev).slice(0, 10) }),
          h("div", { class: "acts", style: "margin-top:8px" }, [h("button", { class: "btn " + (d.blocked ? "" : "d"), onclick: function () {
            var bloq = !d.blocked;
            var go = function () { api("block", { key: k.key, dev: d.dev, blocked: bloq }).then(function () { toast(bloq ? "APARELHO BLOQUEADO" : "APARELHO LIBERADO"); carregaLista(); }).catch(falha); };
            if (bloq) confirma("BLOQUEAR APARELHO?", aparelho(d) + " NÃO VAI MAIS CONSEGUIR USAR ESSA KEY.", "BLOQUEAR", true, go); else go();
          } }, [ico(d.blocked ? "undo" : "ban", 14), d.blocked ? "DESBLOQUEAR" : "BLOQUEAR APARELHO"])])
        ]));
      });
      c.appendChild(dl);
    }
    return c;
  }
  function mais(k) {
    var isO = k.key === "OWNER", owner = S.me.role === "owner", fecha;
    var itens = [
      isO ? null : opc(k.revoked ? "undo" : "ban", k.revoked ? "DESBLOQUEAR KEY" : "BLOQUEAR KEY",
        k.revoked ? "VOLTA A FUNCIONAR NA HORA" : "A KEY PARA E O APP DESLOGA EM ATÉ 1 MIN · APARECE 'CHAVE BLOQUEADA'", !k.revoked, function () {
          fecha();
          api("revoke", { key: k.key, revoked: !k.revoked }).then(function () { toast(k.revoked ? "KEY DESBLOQUEADA" : "KEY BLOQUEADA"); carregaLista(); }).catch(falha);
        }),
      opc("unlink", "SOLTAR APARELHOS", "LIBERA A KEY PRA SER USADA EM OUTRO CELULAR", false, function () {
        fecha();
        confirma("SOLTAR APARELHOS?", "TODOS OS APARELHOS DESSA KEY SAEM DA LISTA. ELA PODE SER USADA EM OUTRO CELULAR.", "SOLTAR", false, function () {
          api("reset", { key: k.key }).then(function () { toast("APARELHOS SOLTOS"); carregaLista(); }).catch(falha);
        });
      }),
      (owner && !isO) ? opc("trash", "EXCLUIR PARA SEMPRE", "APAGA A KEY, OS APARELHOS E O HISTÓRICO DELA", true, function () {
        fecha();
        confirma("EXCLUIR ESSA KEY?", "NÃO DÁ PRA DESFAZER. A KEY, OS APARELHOS E TODO O HISTÓRICO DELA SÃO APAGADOS.", "EXCLUIR", true, function () {
          api("delete", { key: k.key }).then(function () { toast("KEY EXCLUÍDA"); carregaLista(); }).catch(falha);
        });
      }) : null
    ];
    fecha = modal(nome(k), isO ? "SUA KEY DE DONO" : k.key, h("div", { style: "margin-top:8px" }, itens), null);
  }
  var PRESETS = [["1", "1 DIA"], ["7", "7 DIAS"], ["15", "15 DIAS"], ["30", "30 DIAS"], ["90", "90 DIAS"], ["0", "SEM VENCER"], ["outro", "OUTRO"]];
  function escolheDias(atual, comNaoMudar, onPick) {
    var lista = (comNaoMudar ? [["", "NÃO MUDAR"]] : []).concat(PRESETS);
    return h("div", { class: "pills solto" }, lista.map(function (p) {
      return h("button", { class: "pill" + (atual === p[0] ? " on" : ""), text: p[1], onclick: function () { onPick(p[0]); } });
    }));
  }
  function stepper(val, min, max, onCh) {
    var i = h("input", { type: "number", inputmode: "numeric", value: String(val), min: String(min), max: String(max) });
    function set(v) { v = Math.max(min, Math.min(max, parseInt(v, 10) || min)); i.value = String(v); onCh(v); }
    i.addEventListener("change", function () { set(i.value); });
    return h("div", { class: "step" }, [
      h("button", { class: "btn", text: "−", onclick: function () { set((parseInt(i.value, 10) || min) - 1); } }),
      i,
      h("button", { class: "btn", text: "+", onclick: function () { set((parseInt(i.value, 10) || min) + 1); } })
    ]);
  }
  function editar(k) {
    var owner = S.me.role === "owner";
    var E = { label: k.label || "", dias: "", outro: "", dev: k.max_dev };
    var corpo = h("div");
    function desenha() {
      corpo.textContent = "";
      var lab = h("input", { value: E.label, placeholder: "EX.: JOÃO, GRUPO VIP...", maxlength: "60" });
      lab.addEventListener("input", function () { E.label = lab.value; });
      corpo.appendChild(h("div", { class: "field" }, [h("label", { text: "NOME / ETIQUETA" }), lab]));
      corpo.appendChild(h("div", { class: "field" }, [h("label", { text: "VALIDADE A PARTIR DE HOJE" }), escolheDias(E.dias, true, function (v) { E.dias = v; desenha(); })]));
      if (E.dias === "outro") {
        var o = h("input", { type: "number", inputmode: "numeric", value: E.outro, placeholder: "QUANTOS DIAS" });
        o.addEventListener("input", function () { E.outro = o.value; });
        corpo.appendChild(h("div", { class: "field" }, [o]));
      }
      corpo.appendChild(h("div", { class: "field" }, [h("label", { text: "QUANTOS APARELHOS PODEM USAR" }), stepper(E.dev, 1, owner ? 99 : 5, function (v) { E.dev = v; })]));
      corpo.appendChild(h("div", { class: "resumo", text: "HOJE: " + (k.exp ? "VENCE " + data(k.exp) : "NUNCA VENCE") + " · " + (k.devices || []).length + " DE " + k.max_dev + " APARELHOS EM USO" }));
    }
    desenha();
    modal("EDITAR KEY", k.key, corpo, function (fecha) {
      return [
        h("button", { class: "btn g", text: "CANCELAR", onclick: fecha }),
        h("button", { class: "btn p", text: "SALVAR", onclick: function () {
          var body = { key: k.key, label: E.label, maxDev: E.dev };
          if (E.dias === "outro") { if (String(E.outro).trim() === "") return toast("DIGITE OS DIAS", true); body.days = E.outro; }
          else if (E.dias !== "") body.days = E.dias;
          api("update", body).then(function () { fecha(); toast("SALVO"); carregaLista(); }).catch(falha);
        } })
      ];
    });
  }

  // ---- criar
  function criar() {
    var owner = S.me.role === "owner", box = h("div");
    box.appendChild(h("div", { class: "h1", text: "CRIAR KEYS" }));
    box.appendChild(h("div", { class: "lead", text: "ESCOLHA O TIPO, A VALIDADE E QUANTOS APARELHOS CADA KEY ACEITA" }));
    var c = h("div", { class: "card" });
    if (owner) {
      c.appendChild(h("div", { class: "field", style: "margin-top:0" }, [h("label", { text: "TIPO" }), h("div", { class: "seg" }, [["user", "USUÁRIO"], ["staff", "STAFF"]].map(function (r) {
        return h("button", { class: NOVO.role === r[0] ? "on" : null, text: r[1], onclick: function () { NOVO.role = r[0]; render(true); } });
      }))]));
    }
    var lab = h("input", { value: NOVO.label, placeholder: "EX.: JOÃO, GRUPO VIP...", maxlength: "60" });
    lab.addEventListener("input", function () { NOVO.label = lab.value; atualizaResumo(); });
    c.appendChild(h("div", { class: "field", style: owner ? null : "margin-top:0" }, [h("label", { text: "NOME / ETIQUETA" }), lab]));
    c.appendChild(h("div", { class: "field" }, [h("label", { text: "VALIDADE" }), escolheDias(NOVO.dias, false, function (v) { NOVO.dias = v; render(true); })]));
    if (NOVO.dias === "outro") {
      var o = h("input", { type: "number", inputmode: "numeric", value: NOVO.outro, placeholder: "QUANTOS DIAS" });
      o.addEventListener("input", function () { NOVO.outro = o.value; atualizaResumo(); });
      c.appendChild(h("div", { class: "field" }, [o]));
    }
    c.appendChild(h("div", { class: "row", style: "gap:10px;align-items:flex-start" }, [
      h("div", { class: "field grow" }, [h("label", { text: "APARELHOS POR KEY" }), stepper(NOVO.dev, 1, owner ? 99 : 5, function (v) { NOVO.dev = v; atualizaResumo(); })]),
      h("div", { class: "field grow" }, [h("label", { text: "QUANTAS KEYS" }), stepper(NOVO.qtd, 1, 50, function (v) { NOVO.qtd = v; atualizaResumo(); })])
    ]));
    var resumo = h("div", { class: "resumo" });
    function atualizaResumo() {
      var d = NOVO.dias === "outro" ? (parseInt(NOVO.outro, 10) || 0) : parseInt(NOVO.dias, 10) || 0;
      resumo.textContent = "VAI CRIAR " + NOVO.qtd + (NOVO.qtd === 1 ? " KEY" : " KEYS") + " DE " + (NOVO.role === "staff" ? "STAFF" : "USUÁRIO") +
        (NOVO.label.trim() ? " (" + NOVO.label.trim().toUpperCase() + ")" : "") + " · " + (d > 0 ? "VALE " + d + (d === 1 ? " DIA" : " DIAS") : "NUNCA VENCE") +
        " · " + NOVO.dev + (NOVO.dev === 1 ? " APARELHO" : " APARELHOS") + " CADA";
    }
    atualizaResumo();
    c.appendChild(resumo);
    var bt = h("button", { class: "btn p big", style: "margin-top:14px", onclick: function () {
      var dias = NOVO.dias === "outro" ? NOVO.outro : NOVO.dias;
      if (NOVO.dias === "outro" && String(dias).trim() === "") return toast("DIGITE OS DIAS", true);
      bt.setAttribute("disabled", "");
      api("create", { role: owner ? NOVO.role : "user", label: NOVO.label, days: dias, maxDev: NOVO.dev, count: NOVO.qtd }).then(function (j) {
        S.made = j.keys || []; NOVO.label = ""; render(true); carregaLista(); toast(S.made.length === 1 ? "KEY CRIADA" : S.made.length + " KEYS CRIADAS");
      }).catch(function (e) { bt.removeAttribute("disabled"); falha(e); });
    } }, [ico("plus", 16), "CRIAR"]);
    c.appendChild(bt);
    box.appendChild(c);
    if (S.made && S.made.length) {
      var txt = S.made.join("\n");
      box.appendChild(sec("ACABOU DE CRIAR", S.made.length));
      box.appendChild(h("div", { class: "card" }, [
        S.made.map(function (k) {
          return h("div", { class: "made" }, [h("span", { class: "grow keytxt", style: "margin:0;color:var(--c1)", text: k }), h("button", { class: "btn ic", title: "Copiar", onclick: function () { copiar(k); } }, [ico("copy", 15)])]);
        }),
        h("div", { class: "acts" }, [
          h("button", { class: "btn p", onclick: function () { copiar(txt); } }, [ico("copy", 14), S.made.length === 1 ? "COPIAR" : "COPIAR TODAS"]),
          h("button", { class: "btn g", text: "LIMPAR", onclick: function () { S.made = null; render(true); } })
        ])
      ]));
    }
    return box;
  }

  // ---- registros (so dono)
  var MOT = {
    ok: ["ENTROU", "ok", "login"], renew: ["RENOVOU SOZINHO", "", "undo"], invalid: ["KEY ERRADA", "bad", "ban"],
    revoked: ["KEY REVOGADA", "bad", "ban"], expired: ["KEY VENCIDA", "warn", "clock"], blocked: ["APARELHO BLOQUEADO", "bad", "ban"],
    device_limit: ["LIMITE DE APARELHOS", "warn", "phone"], pirata: ["APP PIRATA (MODIFICADO)", "bad", "ban"],
    manutencao: ["EM MANUTENÇÃO", "warn", "clock"]
  };
  function registros() {
    var box = h("div");
    box.appendChild(h("div", { class: "h1", text: "REGISTROS" }));
    box.appendChild(h("div", { class: "lead", text: "TODAS AS TENTATIVAS DE ENTRAR, CERTAS E ERRADAS, COM IP · SÓ O DONO VÊ" }));
    if (!S.log) { box.appendChild(carregando()); return box; }
    var F = [["tudo", "TUDO"], ["ok", "ENTRADAS"], ["falhas", "FALHAS"], ["renew", "RENOVAÇÕES"]];
    var conta = { tudo: S.log.length, ok: 0, falhas: 0, renew: 0 };
    S.log.forEach(function (r) { if (!r.ok) conta.falhas++; else if (r.reason === "renew") conta.renew++; else conta.ok++; });
    box.appendChild(h("div", { class: "pills" }, F.map(function (f) {
      return h("button", { class: "pill" + (S.logf === f[0] ? " on" : ""), onclick: function () { S.logf = f[0]; render(true); } }, [f[1], h("i", { text: String(conta[f[0]]) })]);
    }).concat([h("button", { class: "pill", onclick: function () { S.log = null; render(true); carregaLog(); } }, [ico("undo", 13), "ATUALIZAR"])])));
    var rows = S.log.filter(function (r) {
      if (S.logf === "ok") return r.ok && r.reason !== "renew";
      if (S.logf === "falhas") return !r.ok;
      if (S.logf === "renew") return r.ok && r.reason === "renew";
      return true;
    });
    if (!rows.length) { box.appendChild(vazio("list", "SEM REGISTROS", "NADA NESSE FILTRO.")); return box; }
    var ult = "";
    rows.forEach(function (r) {
      var dk = diaKey(r.t);
      if (dk !== ult) { ult = dk; var dn = diaNome(r.t); box.appendChild(h("div", { class: "dia" }, [h("b", { text: dn[0] }), dn[1]])); }
      var m = MOT[r.reason] || [String(r.reason || "?").toUpperCase(), r.ok ? "ok" : "bad", "dot"];
      var quem = r.key === "OWNER" ? "AUCEROLA" : r.key === "?" ? "KEY DESCONHECIDA" : (r.label ? String(r.label).toUpperCase() + " · " : "") + r.key;
      box.appendChild(h("div", { class: "ev" }, [
        h("span", { class: "ic " + m[1] }, [ico(m[2], 16)]),
        h("div", { class: "grow" }, [h("div", { class: "tt", text: m[0] }), h("div", { class: "sb mono", text: quem }), h("div", { class: "sb mono", text: "IP " + (r.ip || "?") + " · ID " + (r.dev || "?") })]),
        h("div", { class: "hr" }, [hora(r.t)])
      ]));
    });
    return box;
  }

  // ------------------------------------------------------------ entrar / sair
  function telaLogin() {
    app.textContent = "";
    var inp = h("input", { type: "password", placeholder: "COLE SUA KEY AQUI", autocomplete: "off", spellcheck: "false" });
    var bt = h("button", { class: "btn p big", style: "margin-top:12px" }, [ico("login", 16), "ENTRAR"]);
    function go() {
      var k = inp.value.trim();
      if (!k) return;
      KEY = k;
      bt.setAttribute("disabled", "");
      bt.textContent = "ENTRANDO...";
      api("me").then(function (j) {
        S.me = j; S.err = "";
        try { sessionStorage.setItem("nk", KEY); } catch (e) {}
        inicia();
      }).catch(function (e) { S.err = motivo(e.message); KEY = ""; telaLogin(); });
    }
    inp.addEventListener("keydown", function (ev) { if (ev.key === "Enter") go(); });
    bt.addEventListener("click", go);
    app.appendChild(h("div", { class: "login" }, [
      h("div", { class: "mark", text: "N" }),
      h("div", { class: "brand", text: "NOCRY" }),
      h("div", { class: "brandsub", text: "PAINEL DA STAFF" }),
      h("div", { class: "card", style: "margin-top:26px" }, [
        h("div", { class: "field", style: "margin-top:0" }, [h("label", { text: "KEY DE DONO OU DE STAFF" }), inp]),
        bt,
        S.err ? h("div", { class: "err" }, [ico("ban", 14), S.err]) : null
      ]),
      h("div", { class: "foot", text: "A KEY FICA SALVA SÓ NESTA ABA E SOME QUANDO VOCÊ FECHAR ELA." })
    ]));
    setTimeout(function () { inp.focus(); }, 50);
  }
  function sair(negado) {
    try { sessionStorage.removeItem("nk"); } catch (e) {}
    KEY = ""; S.me = null; S.list = null; S.live = null; S.log = null; S.made = null; S.hist.items = null;
    S.err = negado ? "KEY NÃO AUTORIZADA" : "";
    telaLogin();
  }
  function inicia() {
    if (S.tab === "log" && S.me.role !== "owner") S.tab = "live";
    render();
    carregaVivo();
    if (S.tab === "keys" || S.tab === "new") carregaLista();
    if (S.tab === "hist") carregaHist(false);
    if (S.tab === "log") carregaLog();
    if (S.tab === "sup") carregaSup();
    if (S.tab === "mais") { carregaUso(); carregaEv(); carregaSorteio(); }
    if (S.tab === "loja") carregaLoja();
    if (S.tab !== "sup") carregaSup();
  }

  setInterval(function () {
    if (document.hidden || !S.me) return;
    var a = document.activeElement, digitando = a && a.tagName === "INPUT";
    if (document.querySelector(".ov")) return; // nao mexe com modal aberto
    if (S.tab === "live") carregaVivo();
    else if (S.tab === "keys" && !digitando) carregaLista();
    else if (S.tab === "sup" && !digitando) { if (S.conv) { var C = S.conv; api("sup_ver", { key: C.key, dev: C.dev }).then(function (j) { if (S.conv === C && j.msgs.length !== (C.msgs || []).length) { C.msgs = j.msgs; render(true); } }).catch(function () {}); } else carregaSup(); }
  }, 15000);
  document.addEventListener("visibilitychange", function () { if (!document.hidden && S.me && S.tab === "live") carregaVivo(); });

  if (KEY) {
    api("me").then(function (j) { S.me = j; inicia(); }).catch(function () { KEY = ""; telaLogin(); });
  } else telaLogin();
})();
</script>
</body>
</html>`;
