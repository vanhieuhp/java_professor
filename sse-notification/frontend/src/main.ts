import { SseClient, type ConnState, type SseEvent } from './sse-client';
import { TabCoordinator, type TabMessage } from './tab-coordinator';

type Role = 'leader' | 'follower' | 'solo';
type Tone = 'ok' | 'warn' | 'bad' | 'accent' | '';

const params = new URLSearchParams(location.search);
const userId = params.get('user') || 'user1';
const WATCHDOG_MS = Number(params.get('watchdog')) || 15_000;
const sharedRequested = params.get('mode') !== 'solo';
const shared = sharedRequested && TabCoordinator.isSupported();
const lastIdKey = 'sse:lastEventId:' + userId;

const $ = <T extends HTMLElement = HTMLElement>(id: string) => document.getElementById(id) as T;

let role: Role = shared ? 'follower' : 'solo';
let connState: ConnState | 'waiting' = 'waiting';
let client: SseClient | null = null;
let coordinator: TabCoordinator | null = null;
let lastActivityAt = 0;
let stalled = false;
let reconnects = 0;
let seenMaxId = 0;
let notificationCount = 0;
let soloLastEventId: string | null = null;

// shared mode: Last-Event-ID nằm ở localStorage để tab nào lên làm leader cũng resume đúng chỗ.
// solo mode: mỗi tab tự giữ trong memory, vì mỗi tab có kết nối (và khoảng hổng) riêng.
function getLastEventId(): string | null {
  if (!shared) return soloLastEventId;
  try {
    return localStorage.getItem(lastIdKey);
  } catch {
    return seenMaxId ? String(seenMaxId) : null;
  }
}

function saveLastEventId(id: string): void {
  if (!shared) {
    soloLastEventId = id;
    return;
  }
  try {
    const current = Number(localStorage.getItem(lastIdKey) ?? 0);
    if (Number(id) > current) localStorage.setItem(lastIdKey, id);
  } catch {
    /* storage bị chặn: vẫn chạy được, chỉ mất khả năng resume giữa các tab */
  }
}

async function getToken(): Promise<string> {
  const res = await fetch('/auth/demo-login/' + encodeURIComponent(userId), { method: 'POST' });
  if (!res.ok) throw new Error('login failed: HTTP ' + res.status);
  const body = (await res.json()) as { token: string };
  return body.token;
}

function createClient(): SseClient {
  return new SseClient({
    url: '/sse/subscribe',
    getToken,
    getLastEventId,
    watchdogMs: WATCHDOG_MS,
    onEvent: (event) => {
      deliver(event, 'live');
      coordinator?.post({ type: 'event', event });
    },
    onState: (state, detail) => {
      if (state === 'reconnecting') reconnects++;
      stalled = client?.isStalled ?? false;
      applyState(state, detail);
      coordinator?.post({ type: 'state', state, detail });
      broadcastAlive();
    },
    onActivity: (kind) => {
      lastActivityAt = Date.now();
      coordinator?.post({ type: 'activity', kind, at: lastActivityAt });
      broadcastAlive();
    },
  });
}

// Event có id tăng dần theo user (Redis INCR). Bỏ qua id đã thấy: tránh trùng khi replay
// Last-Event-ID chồng với event live, hoặc khi đổi leader giữa các tab.
function deliver(event: SseEvent, via: 'live' | 'relay'): void {
  const id = event.id ? Number(event.id) : NaN;
  if (!Number.isNaN(id)) {
    if (id <= seenMaxId) {
      timeline('warn', 'dup', `bỏ qua event trùng id=${id}`);
      return;
    }
    seenMaxId = id;
    if (via === 'live') saveLastEventId(event.id!);
  }
  notificationCount++;
  const li = document.createElement('li');
  li.className = 'new';
  li.append(span('time', now()), span('tag accent', `#${event.id ?? '-'}`), span('', event.data));
  if (via === 'relay') li.append(span('time', ' (qua tab leader)'));
  $('notifications').prepend(li);
  render();
}

function applyState(state: ConnState, detail: string): void {
  connState = state;
  $('state-detail').textContent = detail;
  const tone: Tone = state === 'open' ? 'ok' : state === 'connecting' ? 'accent' : state === 'reconnecting' ? 'warn' : 'bad';
  timeline(tone, state, detail);
  render();
}

function broadcastAlive(): void {
  if (!coordinator?.isLeader) return;
  coordinator.post({
    type: 'leader-alive',
    tabId: coordinator.tabId,
    stalled,
    lastActivity: lastActivityAt,
    reconnects,
  });
}

function becomeLeader(): void {
  role = 'leader';
  timeline('accent', 'leader', 'tab này lên làm leader → mở kết nối SSE');
  stalled = false;
  client = createClient();
  client.start();
  render();
}

function stepDown(): void {
  role = 'follower';
  client?.stop();
  client = null;
  timeline('warn', 'follower', 'mất quyền leader (bị tab khác steal) → đóng kết nối');
  render();
}

function onTabMessage(msg: TabMessage): void {
  if (coordinator?.isLeader) {
    if (msg.type === 'hello') {
      coordinator.post({ type: 'state', state: connState as ConnState, detail: $('state-detail').textContent ?? '' });
      broadcastAlive();
    } else if (msg.type === 'command') {
      timeline('accent', 'cmd', `nhận lệnh "${msg.cmd}" từ tab follower`);
      if (msg.cmd === 'reconnect') client?.reconnectNow('manual reconnect (from follower)');
      else toggleStall();
    }
    return;
  }

  switch (msg.type) {
    case 'event':
      deliver(msg.event, 'relay');
      break;
    case 'state':
      if (msg.state !== connState) applyState(msg.state, msg.detail);
      else $('state-detail').textContent = msg.detail;
      break;
    case 'activity':
      lastActivityAt = msg.at;
      break;
    case 'leader-alive':
      lastActivityAt = msg.lastActivity;
      reconnects = msg.reconnects;
      if (stalled !== msg.stalled) {
        stalled = msg.stalled;
        render();
      }
      break;
  }
}

function toggleStall(): void {
  if (role === 'follower') {
    coordinator?.post({ type: 'command', cmd: 'toggle-stall' });
    return;
  }
  stalled = !stalled;
  client?.setStalled(stalled);
  timeline('warn', 'stall', stalled ? 'bắt đầu nuốt mọi byte từ server (giả lập treo)' : 'hết giả lập treo');
  broadcastAlive();
  render();
}

function reconnectNow(): void {
  if (role === 'follower') coordinator?.post({ type: 'command', cmd: 'reconnect' });
  else client?.reconnectNow('manual reconnect');
}

async function post(path: string, body?: string): Promise<void> {
  try {
    const res = await fetch(path, {
      method: 'POST',
      headers: { 'Content-Type': 'text/plain' },
      body,
    });
    if (!res.ok) timeline('bad', 'http', `${path} → HTTP ${res.status}`);
  } catch (e) {
    timeline('bad', 'http', `${path} → ${(e as Error).message}`);
  }
}

function span(cls: string, text: string): HTMLSpanElement {
  const el = document.createElement('span');
  el.className = cls;
  el.textContent = text;
  return el;
}

function now(): string {
  return new Date().toLocaleTimeString('vi-VN', { hour12: false });
}

function timeline(tone: Tone, tag: string, text: string): void {
  const li = document.createElement('li');
  li.append(span('time', now()), span('tag ' + tone, tag), span('', text));
  const list = $('timeline');
  list.prepend(li);
  while (list.children.length > 200) list.lastChild?.remove();
}

function render(): void {
  const roleEl = $('role');
  roleEl.textContent = role === 'leader' ? 'LEADER · giữ kết nối' : role === 'follower' ? 'FOLLOWER · nhận qua tab leader' : 'SOLO · kết nối riêng';
  roleEl.className = 'badge ' + (role === 'follower' ? '' : 'accent');

  const stateEl = $('state');
  stateEl.textContent = connState.toUpperCase();
  stateEl.className = 'badge ' + ({ open: 'ok', connecting: 'accent', reconnecting: 'warn', stopped: 'bad', waiting: '' } as const)[connState];

  $('stall-flag').hidden = !stalled;
  $('btn-stall').classList.toggle('on', stalled);
  $('btn-stall').textContent = stalled ? 'Bỏ giả lập treo' : 'Giả lập treo (stall)';
  $('last-id').textContent = getLastEventId() ?? (seenMaxId ? String(seenMaxId) : '–');
  $('reconnects').textContent = String(reconnects);
  $('count').textContent = String(notificationCount);
}

function renderWatchdog(): void {
  const fill = $('watchdog-fill');
  if (!lastActivityAt || connState !== 'open') {
    $('silence').textContent = '–';
    fill.style.width = '0';
    return;
  }
  const silence = Date.now() - lastActivityAt;
  const ratio = Math.min(1, silence / WATCHDOG_MS);
  $('silence').textContent = (silence / 1000).toFixed(1) + 's';
  fill.style.width = ratio * 100 + '%';
  fill.className = 'fill' + (ratio > 0.66 ? ' bad' : ratio > 0.33 ? ' warn' : '');
}

function setupUi(): void {
  $('user').textContent = userId;
  $('watchdog-limit').textContent = WATCHDOG_MS / 1000 + 's';

  const modeLink = (mode: 'shared' | 'solo') => {
    const p = new URLSearchParams(location.search);
    p.set('mode', mode);
    return '?' + p.toString();
  };
  $<HTMLAnchorElement>('mode-shared').href = modeLink('shared');
  $<HTMLAnchorElement>('mode-solo').href = modeLink('solo');
  $(shared ? 'mode-shared' : 'mode-solo').classList.add('active');

  $('hint').textContent = shared
    ? 'Shared: mọi tab cùng user dùng chung 1 kết nối SSE. Đóng tab leader để xem tab khác lên thay.'
    : 'Solo: mỗi tab mở kết nối riêng. Mở quá 5 tab sẽ gặp HTTP 429 (MAX_CONNECTIONS_PER_USER).';

  $('notify-form').addEventListener('submit', (e) => {
    e.preventDefault();
    void post('/notify/' + encodeURIComponent(userId), $<HTMLInputElement>('notify-input').value || 'empty');
  });
  $('btn-burst').addEventListener('click', async () => {
    for (let i = 1; i <= 5; i++) await post('/notify/' + encodeURIComponent(userId), `burst ${i}/5 @ ${now()}`);
  });
  $('btn-disconnect').addEventListener('click', () => void post('/debug/disconnect/' + encodeURIComponent(userId)));
  $('btn-stall').addEventListener('click', toggleStall);
  $('btn-reconnect').addEventListener('click', reconnectNow);
  $('btn-new-tab').addEventListener('click', () => window.open(location.href, '_blank'));
  $('btn-clear').addEventListener('click', () => {
    $('notifications').replaceChildren();
    $('timeline').replaceChildren();
    notificationCount = 0;
    render();
  });

  // Mạng có lại / tab hiện lại: không chờ watchdog, reconnect luôn nếu đang không ở trạng thái open.
  window.addEventListener('online', () => {
    timeline('accent', 'online', 'trình duyệt báo có mạng trở lại');
    if (connState !== 'open') reconnectNow();
  });
  window.addEventListener('offline', () => timeline('bad', 'offline', 'trình duyệt báo mất mạng'));

  window.setInterval(renderWatchdog, 200);
  render();
}

function boot(): void {
  setupUi();
  try {
    seenMaxId = Number(localStorage.getItem(lastIdKey) ?? 0) || 0;
  } catch {
    seenMaxId = 0;
  }
  if (!shared) seenMaxId = 0;

  if (shared) {
    coordinator = new TabCoordinator(userId, {
      onLeaderChange: (isLeader) => (isLeader ? becomeLeader() : stepDown()),
      onMessage: onTabMessage,
      onPeersChange: (count) => ($('tabs').textContent = String(count)),
    });
    $('tab-id').textContent = coordinator.tabId;
    coordinator.start();
    // Leader báo "còn sống" định kỳ, độc lập với SSE: khi đang backoff chờ server lên lại,
    // follower không được hiểu nhầm là leader chết rồi steal lock (gây flapping).
    window.setInterval(broadcastAlive, 2_000);
    timeline('', 'boot', 'shared mode — chờ bầu leader…');
  } else {
    $('tab-id').textContent = 'solo';
    if (sharedRequested) timeline('warn', 'boot', 'trình duyệt không hỗ trợ Web Locks/BroadcastChannel → fallback solo');
    client = createClient();
    client.start();
  }
  render();
}

boot();
