import http from 'k6/http';
import exec from 'k6/execution';
import { WebSocket } from 'k6/websockets';
import { setInterval, setTimeout, clearInterval, clearTimeout } from 'k6/timers';
import { Counter, Trend } from 'k6/metrics';

const WS_URL = __ENV.WS_URL || 'ws://localhost:8080/ws';
const ORIGIN = __ENV.ORIGIN || 'http://localhost:3000';
const METRICS_URL = __ENV.METRICS_URL || '';
const USERS = Number(__ENV.USERS || 50);
const MOVING_RATIO = Number(__ENV.MOVING_RATIO || 1);
const RAMP_SECONDS = Number(__ENV.RAMP_SECONDS || 15);
const HOLD_SECONDS = Number(__ENV.HOLD_SECONDS || 60);

const MOVE_INTERVAL_MS = 100;
const STEP = 3;
const WORLD = { minX: 0, maxX: 320, minY: 30, maxY: 180 };
const LOST_AFTER_MS = 2000;
const STEADY_FROM_MS = (RAMP_SECONDS + 5) * 1000;
const STAY_UNTIL_MS = (RAMP_SECONDS + 5 + HOLD_SECONDS) * 1000;

const moveEcho = new Trend('lounge_move_echo', true);
const receivedMessages = new Counter('lounge_received_messages');
const receivedBytes = new Counter('lounge_received_bytes');
const sentMoves = new Counter('lounge_sent_moves');
const lostEchoes = new Counter('lounge_lost_echoes');
const unexpectedCloses = new Counter('lounge_unexpected_closes');
const joinFailures = new Counter('lounge_join_failures');
const joinTime = new Trend('lounge_join_time', true);
const serverCpu = new Trend('server_process_cpu_percent');
const machineCpu = new Trend('server_system_cpu_percent');

const scenarios = {
  lounge: {
    executor: 'per-vu-iterations',
    vus: USERS,
    iterations: 1,
    maxDuration: `${RAMP_SECONDS + HOLD_SECONDS + 60}s`,
    exec: 'lounge',
  },
};
if (METRICS_URL) {
  scenarios.serverMetrics = {
    executor: 'constant-arrival-rate',
    rate: 1,
    timeUnit: '2s',
    duration: `${HOLD_SECONDS}s`,
    startTime: `${RAMP_SECONDS + 5}s`,
    preAllocatedVUs: 1,
    exec: 'sampleServer',
  };
}

export const options = {
  scenarios,
  thresholds: {
    lounge_move_echo: ['p(95)<200'],
    lounge_unexpected_closes: ['count==0'],
    lounge_join_failures: ['count==0'],
  },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

function frame(command, headers, body = '') {
  const headerLines = Object.entries(headers).map(([key, value]) => `${key}:${value}`).join('\n');
  return `${command}\n${headerLines}\n\n${body}\0`;
}

function parseFrame(data) {
  const separator = data.indexOf('\n\n');
  const head = data.slice(0, separator);
  const body = data.slice(separator + 2, data.endsWith('\0') ? -1 : undefined);
  return { command: head.slice(0, head.indexOf('\n')), body };
}

function clamp(value, min, max) {
  return Math.min(max, Math.max(min, value));
}

function elapsedMs() {
  return Date.now() - exec.scenario.startTime;
}

function myPosition(event, myAvatarId) {
  if (event.type === 'moved') return event.avatar.id === myAvatarId ? event.avatar : undefined;
  if (event.type === 'moves') return event.moves.find((move) => move.id === myAvatarId);
  return undefined;
}

export function lounge() {
  const moving = exec.vu.idInTest <= Math.round(USERS * MOVING_RATIO);
  const startDelayMs = (RAMP_SECONDS * 1000 * (exec.vu.idInTest - 1)) / USERS;
  const position = {
    x: Math.floor(WORLD.minX + Math.random() * (WORLD.maxX - WORLD.minX)),
    y: Math.floor(WORLD.minY + Math.random() * (WORLD.maxY - WORLD.minY)),
  };
  const heading = { x: Math.random() < 0.5 ? -STEP : STEP, y: Math.random() < 0.5 ? -STEP : STEP };
  const pendingEchoes = new Map();

  setTimeout(() => {
    const joinStartedAt = Date.now();
    let myAvatarId = null;
    let moveTimer = null;
    let closing = false;
    const socket = new WebSocket(WS_URL, null, { headers: { Origin: ORIGIN } });

    const leaveAt = setTimeout(() => {
      closing = true;
      if (moveTimer !== null) clearInterval(moveTimer);
      socket.close();
    }, STAY_UNTIL_MS - elapsedMs());

    function sendMove() {
      position.x += heading.x;
      position.y += heading.y;
      if (position.x <= WORLD.minX || position.x >= WORLD.maxX) heading.x = -heading.x;
      if (position.y <= WORLD.minY || position.y >= WORLD.maxY) heading.y = -heading.y;
      position.x = clamp(position.x, WORLD.minX, WORLD.maxX);
      position.y = clamp(position.y, WORLD.minY, WORLD.maxY);
      pendingEchoes.set(`${position.x},${position.y}`, Date.now());
      socket.send(frame('SEND', { destination: '/app/lounge/move', 'content-type': 'application/json' },
        JSON.stringify({ x: position.x, y: position.y, direction: 'down', moving: true })));
      sentMoves.add(1);
    }

    socket.addEventListener('open', () => {
      socket.send(frame('CONNECT', { 'accept-version': '1.2', host: 'localhost', 'heart-beat': '0,0' }));
    });

    socket.addEventListener('message', (event) => {
      const { command, body } = parseFrame(event.data);
      if (command === 'CONNECTED') {
        socket.send(frame('SUBSCRIBE', { id: 'topic', destination: '/topic/lounge' }));
        socket.send(frame('SUBSCRIBE', { id: 'personal', destination: '/user/queue/lounge' }));
        socket.send(frame('SEND', { destination: '/app/lounge/join', 'content-type': 'application/json' },
          JSON.stringify({ nickname: null, coat: 'ginger', x: position.x, y: position.y, direction: 'down', deskId: null })));
        return;
      }
      if (command !== 'MESSAGE') return;
      const steady = elapsedMs() >= STEADY_FROM_MS;
      if (steady) {
        receivedMessages.add(1);
        receivedBytes.add(body.length);
      }
      if (myAvatarId === null) {
        if (body.indexOf('"snapshot"') === -1) return;
        myAvatarId = JSON.parse(body).myAvatarId;
        joinTime.add(Date.now() - joinStartedAt);
        if (moving) moveTimer = setInterval(sendMove, MOVE_INTERVAL_MS);
        return;
      }
      if (body.indexOf(myAvatarId) === -1) return;
      const mine = myPosition(JSON.parse(body), myAvatarId);
      if (mine === undefined) return;
      const sentAt = pendingEchoes.get(`${mine.x},${mine.y}`);
      if (sentAt === undefined) return;
      pendingEchoes.forEach((pendingSentAt, key) => {
        if (pendingSentAt <= sentAt) pendingEchoes.delete(key);
      });
      if (steady) moveEcho.add(Date.now() - sentAt);
    });

    socket.addEventListener('close', () => {
      if (moveTimer !== null) clearInterval(moveTimer);
      clearTimeout(leaveAt);
      if (myAvatarId === null) {
        joinFailures.add(1);
        return;
      }
      if (!closing) unexpectedCloses.add(1);
      const lostBefore = Date.now() - LOST_AFTER_MS;
      pendingEchoes.forEach((sentAt) => {
        if (sentAt >= STEADY_FROM_MS + exec.scenario.startTime && sentAt < lostBefore) lostEchoes.add(1);
      });
    });
  }, startDelayMs);
}

export function sampleServer() {
  const response = http.get(METRICS_URL, { tags: { name: 'metrics' } });
  const body = response.body || '';
  const process = /^process_cpu_usage\S*\s+(\S+)/m.exec(body);
  const system = /^system_cpu_usage\S*\s+(\S+)/m.exec(body);
  if (process) serverCpu.add(Number(process[1]) * 100);
  if (system) machineCpu.add(Number(system[1]) * 100);
}
