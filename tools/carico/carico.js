// Load test for PrismaAC: N mineflayer bots that play "at random" (walk, run, jump, turn their view, hit
// whoever is near, dig) to make the checks work as they would with real players.
// Usage: node carico.js <mineflayer-folder> <host> <port> <count> <seconds> <prefix>
'use strict'
const path = require('path')
const [botDir, host, port, countArg, secondsArg, prefix] = process.argv.slice(2)
const mineflayer = require(path.join(botDir, 'node_modules', 'mineflayer'))
const count = parseInt(countArg, 10)
const seconds = parseInt(secondsArg, 10)

let joined = 0
let kicked = 0
const bots = []

// FIXED random numbers per bot (mulberry32): two runs make the same choices
function rng (seed) {
  let s = seed >>> 0
  return function () {
    s = (s + 0x6D2B79F5) >>> 0
    let t = s
    t = Math.imul(t ^ (t >>> 15), t | 1)
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61)
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}

function play (bot, random) {
  const rand = (a, b) => a + random() * (b - a)
  let yaw = rand(-Math.PI, Math.PI)
  let pitch = 0
  let nextTurn = 0
  let nextHit = 0
  let nextDig = Date.now() + rand(5000, 15000)
  let digging = false
  bot.setControlState('forward', true)
  const timer = setInterval(() => {
    if (!bot.entity) return
    const now = Date.now()
    if (now > nextTurn) {
      yaw += rand(-1.2, 1.2)
      pitch = rand(-0.4, 0.3)
      bot.setControlState('sprint', random() < 0.6)
      bot.setControlState('jump', random() < 0.25)
      bot.setControlState('left', random() < 0.15)
      bot.setControlState('right', random() < 0.15)
      nextTurn = now + rand(800, 3000)
    }
    // the view moves slowly towards the chosen direction (no jumps)
    const cur = bot.entity.yaw
    let d = yaw - cur
    while (d > Math.PI) d -= 2 * Math.PI
    while (d < -Math.PI) d += 2 * Math.PI
    bot.look(cur + d * 0.25 + rand(-0.02, 0.02), pitch + rand(-0.01, 0.01), true).catch(() => {})
    if (now > nextHit) {
      nextHit = now + rand(400, 900)
      const target = bot.nearestEntity(e => e !== bot.entity && (e.type === 'player' || e.type === 'hostile' ||
        e.type === 'mob' || e.type === 'animal') && e.position.distanceTo(bot.entity.position) < 3.2)
      if (target) {
        bot.lookAt(target.position.offset(0, target.height * 0.8, 0), true).catch(() => {})
        bot.attack(target)
      } else if (random() < 0.3) {
        bot.swingArm()
      }
    }
    if (!digging && now > nextDig) {
      nextDig = now + rand(8000, 20000)
      const block = bot.blockAtCursor(4)
      if (block && block.diggable && block.name !== 'bedrock') {
        digging = true
        bot.dig(block, true).catch(() => {}).finally(() => { digging = false })
      }
    }
  }, 100)
  bot.once('end', () => clearInterval(timer))
}

function start (i) {
  const name = prefix + String(i).padStart(3, '0')
  const bot = mineflayer.createBot({ host, port: parseInt(port, 10), username: name, version: '1.21.11', auth: 'offline' })
  bots.push(bot)
  bot.once('spawn', () => {
    joined++
    play(bot, rng(1000 + prefix.charCodeAt(prefix.length - 2) * 100 + i))
  })
  bot.on('kicked', reason => {
    kicked++
    console.log(`[${name}] kicked: ${typeof reason === 'string' ? reason : JSON.stringify(reason)}`)
  })
  bot.on('error', err => console.log(`[${name}] error: ${err.message}`))
}

for (let i = 0; i < count; i++) {
  setTimeout(() => start(i), i * 400)
}

setTimeout(() => console.log(`joined ${joined}/${count}, kicked ${kicked}`), count * 400 + 10000)
setTimeout(() => {
  console.log(`end: joined ${joined}/${count}, kicked ${kicked}`)
  for (const b of bots) {
    try { b.quit() } catch (e) {}
  }
  setTimeout(() => process.exit(0), 2000)
}, seconds * 1000)
