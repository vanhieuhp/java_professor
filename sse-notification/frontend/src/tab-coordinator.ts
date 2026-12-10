import type { ConnState, SseEvent } from './sse-client';

export type TabMessage =
  | { type: 'hello'; tabId: string }
  | { type: 'presence'; tabId: string }
  | { type: 'bye'; tabId: string }
  | { type: 'leader-alive'; tabId: string; stalled: boolean; lastActivity: number; reconnects: number }
  | { type: 'state'; state: ConnState; detail: string }
  | { type: 'activity'; kind: 'ping' | 'event'; at: number }
  | { type: 'event'; event: SseEvent }
  | { type: 'command'; cmd: 'reconnect' | 'toggle-stall' };

export interface TabCoordinatorHandlers {
  onLeaderChange: (isLeader: boolean) => void;
  onMessage: (msg: TabMessage) => void;
  onPeersChange: (count: number) => void;
}

const PRESENCE_INTERVAL_MS = 2_000;
const PEER_EXPIRY_MS = 6_000;
const LEADER_SILENCE_MS = 10_000;

// Nhiều tab dùng chung 1 kết nối SSE:
// - Web Locks bầu đúng 1 tab làm leader (giữ lock tới khi tab đóng -> browser tự nhả lock -> tab kế tiếp lên thay).
// - Chỉ leader mở SSE, rồi relay mọi event sang các tab khác qua BroadcastChannel.
// - Follower có watchdog riêng: leader im lặng quá lâu (tab bị treo/đóng băng) thì steal lock.
export class TabCoordinator {
  readonly tabId = crypto.randomUUID().slice(0, 8);
  private readonly channel: BroadcastChannel;
  private readonly lockName: string;
  private leader = false;
  private queued: AbortController | null = null;
  private lastLeaderSignal = Date.now();
  private readonly peers = new Map<string, number>();

  constructor(userId: string, private readonly handlers: TabCoordinatorHandlers) {
    this.channel = new BroadcastChannel('sse-tabs:' + userId);
    this.lockName = 'sse-leader:' + userId;
  }

  get isLeader(): boolean {
    return this.leader;
  }

  static isSupported(): boolean {
    return 'locks' in navigator && 'BroadcastChannel' in window;
  }

  start(): void {
    this.channel.onmessage = (e: MessageEvent<TabMessage>) => this.receive(e.data);
    this.campaign(false);
    this.post({ type: 'hello', tabId: this.tabId });

    window.setInterval(() => {
      this.post({ type: 'presence', tabId: this.tabId });
      this.prunePeers();
    }, PRESENCE_INTERVAL_MS);

    window.setInterval(() => {
      if (!this.leader && Date.now() - this.lastLeaderSignal > LEADER_SILENCE_MS) {
        this.lastLeaderSignal = Date.now();
        this.campaign(true);
      }
    }, 1_000);

    window.addEventListener('pagehide', () => this.post({ type: 'bye', tabId: this.tabId }));
    this.emitPeers();
  }

  post(msg: TabMessage): void {
    this.channel.postMessage(msg);
  }

  private campaign(steal: boolean): void {
    this.queued?.abort();
    const ctrl = new AbortController();
    this.queued = ctrl;

    // Spec không cho dùng chung steal + signal.
    const options: LockOptions = steal ? { steal: true } : { signal: ctrl.signal };
    navigator.locks
      .request(this.lockName, options, () => {
        if (this.queued === ctrl) this.queued = null;
        this.setLeader(true);
        return new Promise<void>(() => {});
      })
      .catch(() => {
        if (ctrl.signal.aborted) return;
        // Lock bị tab khác steal: xuống làm follower và xếp hàng lại.
        this.setLeader(false);
        this.lastLeaderSignal = Date.now();
        this.campaign(false);
      });
  }

  private setLeader(isLeader: boolean): void {
    if (this.leader === isLeader) return;
    this.leader = isLeader;
    this.handlers.onLeaderChange(isLeader);
  }

  private receive(msg: TabMessage): void {
    switch (msg.type) {
      case 'hello':
      case 'presence':
        this.peers.set(msg.tabId, Date.now());
        this.emitPeers();
        if (msg.type === 'hello') this.post({ type: 'presence', tabId: this.tabId });
        break;
      case 'bye':
        this.peers.delete(msg.tabId);
        this.emitPeers();
        break;
      case 'leader-alive':
        this.peers.set(msg.tabId, Date.now());
        this.lastLeaderSignal = Date.now();
        break;
      case 'state':
      case 'activity':
      case 'event':
        this.lastLeaderSignal = Date.now();
        break;
    }
    this.handlers.onMessage(msg);
  }

  private prunePeers(): void {
    const now = Date.now();
    for (const [id, seen] of this.peers) {
      if (now - seen > PEER_EXPIRY_MS) this.peers.delete(id);
    }
    this.emitPeers();
  }

  private emitPeers(): void {
    this.handlers.onPeersChange(this.peers.size + 1);
  }
}
