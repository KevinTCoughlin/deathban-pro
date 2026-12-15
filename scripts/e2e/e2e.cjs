'use strict'

// Headless client test against a Paper 26.3 server with DeathBan Pro.
// Upstream PrismarineJS mineflayer has no 26.3 release (issue 4213).
// @wp2508/mineflayer@4.42.10 speaks protocol 777.
//
// It checks what a player's client is sent: the death-ban title and its
// timings, the kick, the login denial while banned, the return title and
// message (once each), a MiniMessage value in messages.yml, a ban title
// changed in messages.yml, the reply to a reload of a config.yml with
// several bad values or that is not YAML, the new-player grace period,
// death-causes rules: an ignored cause, an unknown one, and a ban length, and
// the plugin API through a test plugin (scripts/e2e/run.sh installs it): its
// events, a query, a pardon, and a cancelled ban.

const fs = require('fs')
const net = require('net')
const path = require('path')
const mineflayer = require('@wp2508/mineflayer')
const nbt = require('prismarine-nbt')

const host = process.env.E2E_HOST || '127.0.0.1'
const port = Number(process.env.E2E_PORT || 25567)
const rconPort = Number(process.env.RCON_PORT || 25587)
const rconPassword = process.env.RCON_PASSWORD || 'deathban-e2e'
const banSeconds = Number(process.env.E2E_BAN_SECONDS || 12)
const serverDir = process.env.SERVER_DIR
const NAME = 'DbProbe'
// Joins only in the last step, so it is a new player there.
const NEWCOMER = 'DbNewcomer'
// The API test plugin cancels every death ban of this player.
const IMMUNE = 'DbImmune'

const results = []
let failures = 0

function pass(name) {
  results.push(`PASS ${name}`)
}

function fail(name, detail) {
  failures += 1
  results.push(`FAIL ${name}: ${detail}`)
}

function check(name, ok, detail) {
  if (ok) pass(name)
  else fail(name, detail)
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

function sendPacket(socket, id, type, payload) {
  const body = Buffer.from(payload, 'utf8')
  const data = Buffer.alloc(4 + 4 + body.length + 2)
  data.writeInt32LE(id, 0)
  data.writeInt32LE(type, 4)
  body.copy(data, 8)
  const header = Buffer.alloc(4)
  header.writeInt32LE(data.length, 0)
  socket.write(Buffer.concat([header, data]))
}

function rcon(command) {
  return new Promise((resolve, reject) => {
    const socket = net.connect(rconPort, host)
    let buf = Buffer.alloc(0)
    let stage = 'auth'
    const finish = (err, value) => {
      socket.destroy()
      if (err) reject(err)
      else resolve(value)
    }
    socket.setTimeout(8000, () => finish(new Error(`rcon timeout: ${command}`)))
    socket.on('error', (err) => finish(err))
    socket.on('connect', () => sendPacket(socket, 1, 3, rconPassword))
    socket.on('data', (chunk) => {
      buf = Buffer.concat([buf, chunk])
      while (buf.length >= 4) {
        const length = buf.readInt32LE(0)
        if (buf.length < 4 + length) return
        const packet = buf.subarray(4, 4 + length)
        buf = buf.subarray(4 + length)
        const id = packet.readInt32LE(0)
        const payload = packet.subarray(8, packet.length - 2).toString('utf8')
        if (stage === 'auth') {
          if (id === -1) {
            finish(new Error('rcon auth failed'))
            return
          }
          stage = 'command'
          sendPacket(socket, 2, 2, command)
          continue
        }
        if (id === 2) {
          finish(null, payload)
          return
        }
      }
    })
  })
}

// A text component as the client receives it: NBT in the play state, a JSON
// string in the login state.
function plainComponent(raw) {
  if (typeof raw === 'string') {
    try {
      return JSON.parse(raw)
    } catch {
      return raw
    }
  }
  if (raw && typeof raw === 'object' && 'type' in raw && 'value' in raw) return nbt.simplify(raw)
  return raw
}

// Flatten a component into styled runs and write them as
// "<color+bold>text<color>text". A child takes its parent's style.
function styled(raw) {
  const runs = []
  const walk = (node, inherited) => {
    if (node === null || node === undefined) return
    if (typeof node === 'string' || typeof node === 'number') {
      runs.push({ text: String(node), ...inherited })
      return
    }
    if (Array.isArray(node)) {
      for (const child of node) walk(child, inherited)
      return
    }
    const style = {
      color: node.color !== undefined ? node.color : inherited.color,
      bold: node.bold !== undefined ? Boolean(node.bold) : inherited.bold,
    }
    // In a mixed NBT list a bare string arrives as a compound with an empty key.
    const text = node.text !== undefined ? node.text : node['']
    if (text !== undefined && text !== '') runs.push({ text: String(text), ...style })
    if (node.translate !== undefined) runs.push({ text: `{${node.translate}}`, ...style })
    walk(node.extra, style)
  }
  walk(plainComponent(raw), { color: undefined, bold: false })
  let out = ''
  let last = null
  for (const run of runs) {
    const tag = `<${run.color || 'plain'}${run.bold ? '+bold' : ''}>`
    if (tag !== last) out += tag
    last = tag
    out += run.text
  }
  return out
}

function connect(username = NAME) {
  const seen = []
  const waiters = []
  const state = { spawned: false, loggedIn: false, ended: false, kick: null }
  const bot = mineflayer.createBot({ host, port, username, auth: 'offline', version: '26.3' })
  const notify = () => {
    for (const waiter of [...waiters]) waiter()
  }
  bot._client.on('packet', (data, meta) => {
    seen.push({ at: Date.now(), state: meta.state, name: meta.name, data })
    notify()
  })
  bot.on('login', () => {
    state.loggedIn = true
  })
  bot.on('spawn', () => {
    state.spawned = true
    notify()
  })
  bot.on('kicked', (reason, loggedIn) => {
    state.kick = { at: Date.now(), reason, loggedIn }
    notify()
  })
  bot.on('end', () => {
    state.ended = true
    notify()
  })
  bot.on('error', () => {})

  // Wait until test() returns something, or give up.
  const until = (test, what, timeoutMs = 15000) =>
    new Promise((resolve, reject) => {
      const attempt = () => {
        let value
        try {
          value = test()
        } catch (err) {
          finish(err)
          return true
        }
        if (value) {
          finish(null, value)
          return true
        }
        return false
      }
      const finish = (err, value) => {
        clearTimeout(timer)
        const index = waiters.indexOf(attempt)
        if (index >= 0) waiters.splice(index, 1)
        if (err) reject(err)
        else resolve(value)
      }
      const timer = setTimeout(() => finish(new Error(`timed out waiting for ${what}`)), timeoutMs)
      if (!attempt()) waiters.push(attempt)
    })

  const packets = (name, since = 0) => seen.filter((p) => p.name === name && p.at >= since)
  const packet = (name, since = 0) => packets(name, since)[0]
  return { bot, seen, state, until, packets, packet }
}

async function joined(session) {
  await session.until(() => session.state.spawned || session.state.ended, 'the join')
  if (!session.state.spawned) {
    throw new Error(`could not join: ${styled(session.state.kick && session.state.kick.reason)}`)
  }
  // Let the join settle (respawn point, first chunks) before acting.
  await sleep(1500)
}

const DATE = '[^\\n<]+'

function escapeRegex(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

// Kill the player, and check the title and the kick that follow.
async function dieAndGetBanned(session, label, { offense, duration, wantTitle = '<red+bold>YOU DIED' }) {
  const start = Date.now()
  const reply = await rcon(`kill ${NAME}`)
  check(`${label}: the server killed the player`, reply.includes('Killed'), reply)

  await session.until(
    () => session.packet('set_title_text', start) && session.packet('set_title_subtitle', start),
    'the death-ban title',
  )
  const title = session.packet('set_title_text', start)
  check(`${label}: title is ${wantTitle}`, styled(title.data.text) === wantTitle, styled(title.data.text))
  const subtitle = styled(session.packet('set_title_subtitle', start).data.text)
  check(
    `${label}: subtitle is gray "Banned for" and a yellow ${duration}`,
    subtitle === `<gray>Banned for <yellow>${duration}`,
    subtitle,
  )
  const times = session.packet('set_title_time', start)
  check(
    `${label}: title times are 10 / 70 / 20 ticks`,
    times && times.data.fadeIn === 10 && times.data.stay === 70 && times.data.fadeOut === 20,
    JSON.stringify(times && times.data),
  )

  await session.until(() => session.state.kick, 'the kick', 12000)
  const kick = session.state.kick
  const text = styled(kick.reason)
  const want = new RegExp(
    '^' +
      escapeRegex('<red+bold>Death Ban\n\n<gray>You have been temporarily banned for dying.\nOffense Level: <red>') +
      offense +
      escapeRegex('\n<gray>Duration: <yellow>') +
      duration +
      escapeRegex('\n\n<gray>Return: <green>') +
      DATE +
      '\\n$',
  )
  check(`${label}: kick message has the wording and colors`, want.test(text), JSON.stringify(text))
  check(`${label}: the kick came while playing, not at login`, kick.loggedIn === true, String(kick.loggedIn))
  // The plugin kicks 60 ticks after the title, so the title can be read.
  const gap = kick.at - title.at
  check(`${label}: the kick came about 3 s after the title`, gap >= 2000 && gap <= 8000, `${gap} ms`)
  await session.until(() => session.state.ended, 'the connection to close')
}

async function deniedWhileBanned(label, { offense }) {
  const session = connect()
  await session.until(() => session.state.ended || session.state.spawned, 'the login denial')
  check(`${label}: a banned player does not get in`, !session.state.spawned && !session.state.loggedIn, 'joined')
  const kick = session.state.kick
  check(`${label}: the denial came before joining`, Boolean(kick) && kick.loggedIn === false, JSON.stringify(kick))
  const text = styled(kick && kick.reason)
  const match = new RegExp(
    '^' +
      escapeRegex('<red+bold>Death Ban\n\n<gray>You have been temporarily banned for dying.\nDuration: <yellow>') +
      '(\\d+)s' +
      escapeRegex('\n<gray>Offense Level: <red>') +
      offense +
      escapeRegex('\n\n<gray>Return: <green>') +
      DATE +
      '\\n$',
  ).exec(text)
  check(`${label}: login denial is the messages.yml kick message, with its colors`, Boolean(match), JSON.stringify(text))
  if (match) {
    const left = Number(match[1])
    check(`${label}: the denial shows the time left`, left >= 1 && left <= banSeconds, `${left}s`)
  }
  if (!session.state.ended) session.bot.quit()
}

// Join after the ban has ended, and check the return title and message.
async function returnsOnce(label) {
  const session = connect()
  await joined(session)
  // Paper validates the login twice. The title and the message must not double.
  await sleep(4000)
  const titles = session.packets('set_title_text').map((p) => styled(p.data.text))
  check(`${label}: one return title`, titles.length === 1, JSON.stringify(titles))
  check(`${label}: return title is green bold WELCOME BACK`, titles[0] === '<green+bold>WELCOME BACK', titles[0])
  const subtitles = session.packets('set_title_subtitle').map((p) => styled(p.data.text))
  check(
    `${label}: return subtitle is gray`,
    subtitles.length === 1 && subtitles[0] === '<gray>Your ban has expired',
    JSON.stringify(subtitles),
  )
  const chat = session
    .packets('system_chat')
    .map((p) => styled(p.data.content))
    .filter((line) => line.includes('You have returned'))
  check(`${label}: one return message`, chat.length === 1, JSON.stringify(chat))
  check(
    `${label}: return message has the prefix and its colors`,
    chat[0] === '<dark_gray>[<red>DeathBan<dark_gray>]<plain> <green>You have returned from your death ban. Be careful!',
    JSON.stringify(chat[0]),
  )
  return session
}

async function waitOutBan() {
  await sleep(banSeconds * 1000 + 500)
}

async function main() {
  if (!serverDir) throw new Error('SERVER_DIR is not set')
  const dataDir = path.join(serverDir, 'plugins', 'DeathBanPro')
  const configFile = path.join(dataDir, 'config.yml')
  const messagesFile = path.join(dataDir, 'messages.yml')
  const goodConfig = fs.readFileSync(configFile, 'utf8')
  const duration = `${banSeconds}s`

  // 1. The first death bans: title, then the kick.
  let session = connect()
  await joined(session)
  await dieAndGetBanned(session, 'first ban', { offense: 1, duration })

  // 2. Reconnecting during the ban is denied at login.
  await deniedWhileBanned('during the ban', { offense: 1 })

  // 3. A reload of a config.yml with three bad values is refused, and the one
  //    reply names all three. The 77s ban length in that file is valid, and
  //    must not be taken either.
  const badConfig = goodConfig
    .replace('mode: individual', 'mode: teams')
    .replace('duration: 24h', 'duration: later')
    .replace('max-deaths: 1', 'max-deaths: 0')
    .replaceAll(`${banSeconds}s`, '77s')
  if (badConfig.split('77s').length !== 4 || !badConfig.includes('mode: teams')) {
    throw new Error('could not write the bad config.yml')
  }
  fs.writeFileSync(configFile, badConfig)
  const refused = await rcon('deathban reload')
  check('bad reload: it is refused', refused.includes('Configuration was not reloaded'), JSON.stringify(refused))
  for (const problem of ["mode must be 'individual' or 'shared'", 'rolling-window.duration', 'rolling-window.max-deaths']) {
    check(`bad reload: the reply names ${problem}`, refused.includes(problem), JSON.stringify(refused))
  }

  // 3b. A config.yml that is not YAML is refused, and the reply says so. Bukkit
  //     loads such a file as empty over the shipped config.yml, and the reply
  //     named ban-durations instead. Step 5 checks the old settings still hold.
  fs.writeFileSync(configFile, `${goodConfig}\nbroken: [\n`)
  const unparsed = await rcon('deathban reload')
  check(
    'reload of a config.yml that is not YAML: it is refused',
    unparsed.includes('Configuration was not reloaded') && unparsed.includes('config.yml is not valid YAML'),
    JSON.stringify(unparsed),
  )

  // 4. After the ban: the return title and message, once each. messages.yml
  //    still has its legacy & codes here.
  await waitOutBan()
  session = await returnsOnce('first return (legacy & codes)')

  // 5. The refused reload kept the old settings: one death still bans, for
  //    the old length, at the next offense level.
  await dieAndGetBanned(session, 'second ban, after the refused reload', { offense: 2, duration })

  // 6. A MiniMessage value beside the legacy ones. return.title is read from
  //    messages.yml.
  fs.writeFileSync(configFile, goodConfig)
  const messages = fs.readFileSync(messagesFile, 'utf8')
  const legacyTitle = 'title: "&a&lWELCOME BACK"'
  if (!messages.includes(legacyTitle)) throw new Error('messages.yml has no legacy return title to replace')
  fs.writeFileSync(messagesFile, messages.replace(legacyTitle, 'title: "<green><bold>WELCOME BACK"'))
  const reloaded = await rcon('deathban reload')
  check('good reload: it is accepted', reloaded.includes('Configuration reloaded'), JSON.stringify(reloaded))
  await waitOutBan()
  session = await returnsOnce('second return (MiniMessage title)')

  // 7. A ban.title changed in messages.yml replaces the theme's title. The
  //    subtitle and the kick, unchanged in the file, still come from the theme.
  const legacyBanTitle = 'title: "&c&lYOU DIED"'
  const edited = fs.readFileSync(messagesFile, 'utf8')
  if (!edited.includes(legacyBanTitle)) throw new Error('messages.yml has no legacy ban title to replace')
  fs.writeFileSync(messagesFile, edited.replace(legacyBanTitle, 'title: "<gold><bold>GAME OVER"'))
  const again = await rcon('deathban reload')
  check('reload with a changed ban.title: it is accepted', again.includes('Configuration reloaded'), JSON.stringify(again))
  await dieAndGetBanned(session, 'third ban, with ban.title changed', {
    offense: 3,
    duration,
    wantTitle: '<gold+bold>GAME OVER',
  })

  // 8. New-player grace period. A player who first joined within it is told so
  //    on joining, is not banned or kicked for dying, the death is not counted,
  //    and /deathban check shows the time left. This uses the server's own
  //    first-played time for a player who has never joined before.
  fs.writeFileSync(configFile, `${goodConfig}\ngrace-period:\n  enabled: true\n  duration: 1h\n`)
  const graceReload = await rcon('deathban reload')
  check('reload with a grace period: it is accepted', graceReload.includes('Configuration reloaded'), JSON.stringify(graceReload))
  const newcomer = connect(NEWCOMER)
  await joined(newcomer)
  const chatSince = (since, text) =>
    newcomer
      .packets('system_chat', since)
      .map((p) => styled(p.data.content))
      .filter((line) => line.includes(text))
  await newcomer.until(() => chatSince(0, 'new-player grace period').length > 0, 'the grace notice on joining')
  pass('grace: a new player is told about the grace period on joining')
  const killedAt = Date.now()
  const killed = await rcon(`kill ${NEWCOMER}`)
  check('grace: the server killed the new player', killed.includes('Killed'), killed)
  await newcomer.until(() => chatSince(killedAt, 'this death did not count').length > 0, 'the grace death message')
  pass('grace: the death message says it did not count')
  // A ban would show its title now and kick 3 s later.
  await sleep(5000)
  check('grace: no death-ban title', newcomer.packets('set_title_text', killedAt).length === 0, 'title shown')
  check('grace: no kick', !newcomer.state.kick && !newcomer.state.ended, JSON.stringify(newcomer.state.kick))
  // RCON replies carry legacy § color codes.
  const checked = (await rcon(`deathban check ${NEWCOMER}`)).replace(/\u00a7./g, '')
  check('grace: the death was not counted', checked.includes('Deaths: 0/1'), JSON.stringify(checked))
  check(
    'grace: /deathban check shows the time left',
    checked.includes(`${NEWCOMER} is in the new-player grace period: 59m`),
    JSON.stringify(checked),
  )

  // 9. Death-cause rules, with the grace period off again. A rule naming an old
  //    DamageCause name is refused with the damage type to use.
  fs.writeFileSync(configFile, `${goodConfig}\ndeath-causes:\n  types:\n    VOID: ignore\n`)
  const unknownCause = await rcon('deathban reload')
  check(
    'death causes: a reload naming an unknown damage type is refused',
    unknownCause.includes('Configuration was not reloaded') &&
      unknownCause.includes("unknown damage type 'VOID'") &&
      unknownCause.includes('use out_of_world'),
    JSON.stringify(unknownCause),
  )
  // /kill (generic_kill) is ignored and named in messages.yml; a fall bans for 20s
  // instead of the usual length.
  fs.writeFileSync(
    configFile,
    `${goodConfig}\ndeath-causes:\n  types:\n    generic_kill: ignore\n    fall:\n      ban-duration: 20s\n`,
  )
  const named = fs.readFileSync(messagesFile, 'utf8')
  if (!named.includes('  names: {}')) throw new Error('messages.yml has no death-causes names to replace')
  fs.writeFileSync(messagesFile, named.replace('  names: {}', '  names:\n    generic_kill: "the kill command"'))
  const causesReload = await rcon('deathban reload')
  check('death causes: the reload is accepted', causesReload.includes('Configuration reloaded'), JSON.stringify(causesReload))
  await newcomer.until(() => newcomer.bot.health > 0, 'the new player to respawn')
  const ignoredAt = Date.now()
  const ignoredKill = await rcon(`kill ${NEWCOMER}`)
  check('death causes: the server killed the new player', ignoredKill.includes('Killed'), ignoredKill)
  await newcomer.until(
    () => chatSince(ignoredAt, 'That death (the kill command) did not count.').length > 0,
    'the ignored-cause message',
  )
  pass('death causes: the player is told the death did not count, with the configured name')
  await sleep(5000)
  check('death causes: no death-ban title', newcomer.packets('set_title_text', ignoredAt).length === 0, 'title shown')
  check('death causes: no kick', !newcomer.state.kick && !newcomer.state.ended, JSON.stringify(newcomer.state.kick))
  check(
    'death causes: no grace message, grace is off',
    chatSince(ignoredAt, 'grace period').length === 0,
    JSON.stringify(chatSince(ignoredAt, 'grace')),
  )
  const afterIgnored = (await rcon(`deathban check ${NEWCOMER}`)).replace(/\u00a7./g, '')
  check('death causes: the ignored death was not counted', afterIgnored.includes('Deaths: 0/1'), JSON.stringify(afterIgnored))

  // A fall (the vanilla /damage command, so the real damage source) is counted and
  // bans for the rule's 20s, not the usual length.
  await newcomer.until(() => newcomer.bot.health > 0, 'the new player to respawn')
  const fellAt = Date.now()
  const fell = await rcon(`damage ${NEWCOMER} 1000 minecraft:fall`)
  check('death causes: the server applied fall damage', fell.includes('Applied'), fell)
  await newcomer.until(() => newcomer.packet('set_title_subtitle', fellAt), 'the death-ban title for a fall')
  const fallSubtitle = styled(newcomer.packet('set_title_subtitle', fellAt).data.text)
  check('death causes: the fall ban lasts the rule\'s 20s', fallSubtitle === '<gray>Banned for <yellow>20s', fallSubtitle)
  await newcomer.until(() => newcomer.state.kick, 'the kick after a fall', 12000)
  pass('death causes: the fall death bans and kicks')

  // 10. The plugin API, through the DeathBanApiProbe test plugin. It found the
  //     API in the services manager at startup, and logged the Ban events so far
  //     and the first ban's expiry event. Its lines are in the server log.
  const logFile = path.join(serverDir, 'e2e.log')
  const probeLog = () =>
    fs
      .readFileSync(logFile, 'utf8')
      .split('\n')
      .filter((line) => line.includes('[DeathBanApiProbe]'))
  const logged = (text) => probeLog().some((line) => line.includes(text))
  check('api: the test plugin found the API, version 1', logged('DeathBan API found: version 1 (built against 1), mode INDIVIDUAL'), JSON.stringify(probeLog()))
  check('api: a Ban event for the first ban, with its length and offense', logged(`ban ${NAME} for ${banSeconds}s at offense 1`), JSON.stringify(probeLog()))
  check('api: a Ban event for the fall, with the death-causes length', logged(`ban ${NEWCOMER} for 20s at offense 1`), JSON.stringify(probeLog()))
  check('api: an expiry event for an ended ban', logged(`expire ${NAME}`), JSON.stringify(probeLog()))

  // A query and a pardon through the API, while the new player is banned.
  const status = await rcon(`apiprobe status ${NEWCOMER}`)
  check('api: isBanned and the offense level through the API', status.includes(`${NEWCOMER} banned=true offense=1 history=1`), JSON.stringify(status))
  const pardoned = await rcon(`apiprobe pardon ${NEWCOMER}`)
  check('api: a pardon through the API succeeds', pardoned.includes('pardoned=true'), JSON.stringify(pardoned))
  const afterPardon = await rcon(`apiprobe status ${NEWCOMER}`)
  check('api: the pardon ended the ban, and is in the history', afterPardon.includes(`${NEWCOMER} banned=false offense=1 history=2`), JSON.stringify(afterPardon))
  check('api: a Pardon event, with the actor', logged(`pardon ${NEWCOMER} by ApiProbe`), JSON.stringify(probeLog()))
  const pardonedCheck = (await rcon(`deathban check ${NEWCOMER}`)).replace(/\u00a7./g, '')
  check('api: /deathban check agrees the player is not banned', !pardonedCheck.includes('currently banned'), JSON.stringify(pardonedCheck))
  const back = connect(NEWCOMER)
  await joined(back)
  pass('api: the pardoned player can join again')
  back.bot.quit()

  // A ban the test plugin cancels: no title and no kick, and no offense; the
  // death itself is still counted, as the API documents.
  fs.writeFileSync(configFile, goodConfig)
  const plainReload = await rcon('deathban reload')
  check('api: reload without death-causes rules is accepted', plainReload.includes('Configuration reloaded'), JSON.stringify(plainReload))
  const immune = connect(IMMUNE)
  await joined(immune)
  const immuneAt = Date.now()
  const immuneKill = await rcon(`kill ${IMMUNE}`)
  check('api: the server killed the immune player', immuneKill.includes('Killed'), immuneKill)
  await sleep(5000)
  check('api: a cancelled ban shows no death-ban title', immune.packets('set_title_text', immuneAt).length === 0, 'title shown')
  check('api: a cancelled ban does not kick', !immune.state.kick && !immune.state.ended, JSON.stringify(immune.state.kick))
  check('api: the test plugin cancelled the ban at offense 1', logged(`cancelled the ban of ${IMMUNE} at offense 1`), JSON.stringify(probeLog()))
  check('api: no Ban event for the cancelled ban', !logged(`ban ${IMMUNE} for`), JSON.stringify(probeLog()))
  const immuneCheck = (await rcon(`deathban check ${IMMUNE}`)).replace(/\u00a7./g, '')
  check(
    'api: a cancelled ban is no offense, and the death still counts',
    immuneCheck.includes(`${IMMUNE}'s offense level: 0, Deaths: 1/1`),
    JSON.stringify(immuneCheck),
  )
  immune.bot.quit()
}

main()
  .catch((err) => fail('the test ran to its end', err.stack || String(err)))
  .finally(() => {
    for (const line of results) console.log(line)
    console.log(failures === 0 ? `${results.length} checks passed` : `${failures} of ${results.length} checks FAILED`)
    process.exit(failures === 0 ? 0 : 1)
  })
