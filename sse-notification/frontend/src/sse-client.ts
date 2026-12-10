export interface SseEvent {
  id: string | null;
  name: string;
  data: string;
}

export type ConnState = 'connecting' | 'open' | 'reconnecting' | 'stopped';

export interface SseClientOptions {
  url: string;
  getToken: () => Promise<string>;
  getLastEventId: () => string | null;
  watchdogMs: number;
  onEvent: (event: SseEvent) => void;
  onState: (state: ConnState, detail: string) => void;
  onActivity: (kind: 'ping' | 'event') => void;
}

class HttpError extends Error {
  constructor(readonly status: number) {
    super('HTTP ' + status);
  }
}

class WatchdogTimeout extends Error {}

const BACKOFF_BASE_MS = 1_000;
const BACKOFF_CAP_MS = 30_000;
const TOO_MANY_CONNECTIONS_MIN_MS = 10_000;

export class SseClient {
  private running = false;
  private attempt = 0;
  private abort: AbortController | null = null;
  private lastActivityAt = 0;
  private watchdogTimer: number | null = null;
  private wakeUp: (() => void) | null = null;
  private stalledConnection: AbortController | null = null;

  constructor(private readonly opts: SseClientOptions) {}

  get lastActivity(): number {
    return this.lastActivityAt;
  }

  get isStalled(): boolean {
    return this.stalledConnection !== null && this.stalledConnection === this.abort;
  }

  start(): void {
    if (this.running) return;
    this.running = true;
    void this.loop();
  }

  stop(): void {
    this.running = false;
    this.abort?.abort(new Error('stopped'));
    this.wakeUp?.();
  }

  reconnectNow(reason: string): void {
    this.attempt = 0;
    this.abort?.abort(new Error(reason));
    this.wakeUp?.();
  }

  // Giả lập kết nối "treo": TCP vẫn mở nhưng không byte nào tới được app
  // (proxy buffer, NAT drop, Wi-Fi đổi mạng...). Chỉ áp dụng cho kết nối hiện tại,
  // giống thực tế: kết nối mới sau reconnect là một đường TCP khác, chạy bình thường.
  setStalled(stalled: boolean): void {
    this.stalledConnection = stalled ? this.abort : null;
  }

  private async loop(): Promise<void> {
    while (this.running) {
      let detail = 'stream ended by server';
      let minDelay = 0;
      try {
        await this.connectOnce();
      } catch (e) {
        detail = this.describe(e);
        if (e instanceof HttpError && e.status === 429) minDelay = TOO_MANY_CONNECTIONS_MIN_MS;
      } finally {
        this.disarmWatchdog();
        this.abort = null;
      }
      if (!this.running) break;

      const delay = Math.max(minDelay, this.nextBackoff());
      this.opts.onState('reconnecting', `${detail} — retry in ${(delay / 1000).toFixed(1)}s`);
      await this.sleep(delay);
    }
    this.opts.onState('stopped', 'client stopped');
  }

  private async connectOnce(): Promise<void> {
    const abort = new AbortController();
    this.abort = abort;
    this.opts.onState('connecting', this.attempt === 0 ? 'opening stream' : `attempt #${this.attempt + 1}`);

    // Watchdog bật ngay từ lúc connect: fetch cũng có thể treo trước khi có response header.
    this.touch();
    this.armWatchdog(abort);

    const token = await this.opts.getToken();
    const headers: Record<string, string> = {
      Authorization: 'Bearer ' + token,
      Accept: 'text/event-stream',
    };
    const lastEventId = this.opts.getLastEventId();
    if (lastEventId) headers['Last-Event-ID'] = lastEventId;

    const res = await fetch(this.opts.url, { headers, signal: abort.signal, cache: 'no-store' });
    if (!res.ok) throw new HttpError(res.status);
    if (!res.headers.get('content-type')?.includes('text/event-stream')) {
      throw new Error('unexpected content-type: ' + res.headers.get('content-type'));
    }
    if (!res.body) throw new Error('response has no body');

    this.attempt = 0;
    this.touch();
    this.opts.onState('open', lastEventId ? `resumed after id=${lastEventId}` : 'fresh stream');

    await this.readStream(res.body);
  }

  private async readStream(body: ReadableStream<Uint8Array>): Promise<void> {
    const reader = body.getReader();
    const decoder = new TextDecoder();
    const parser = new SseParser(
      (event) => {
        this.opts.onActivity('event');
        this.opts.onEvent(event);
      },
      () => this.opts.onActivity('ping'),
    );

    try {
      while (true) {
        const { value, done } = await reader.read();
        if (done) return;
        if (this.isStalled) continue;
        this.touch();
        parser.feed(decoder.decode(value, { stream: true }));
      }
    } finally {
      reader.releaseLock();
    }
  }

  private touch(): void {
    this.lastActivityAt = Date.now();
  }

  // Server gửi ": ping" mỗi 5s. Không nhận được byte nào trong watchdogMs => coi như kết nối chết,
  // tự abort để vòng loop reconnect kèm Last-Event-ID, thay vì để người dùng nhìn màn hình "treo mãi".
  private armWatchdog(abort: AbortController): void {
    this.disarmWatchdog();
    this.watchdogTimer = window.setInterval(() => {
      const silentFor = Date.now() - this.lastActivityAt;
      if (silentFor > this.opts.watchdogMs) {
        abort.abort(new WatchdogTimeout(`watchdog: no data for ${(silentFor / 1000).toFixed(1)}s`));
      }
    }, 500);
  }

  private disarmWatchdog(): void {
    if (this.watchdogTimer !== null) {
      clearInterval(this.watchdogTimer);
      this.watchdogTimer = null;
    }
  }

  // Exponential backoff + full jitter: tránh việc hàng nghìn client cùng reconnect một lúc khi server restart.
  private nextBackoff(): number {
    const ceiling = Math.min(BACKOFF_CAP_MS, BACKOFF_BASE_MS * 2 ** this.attempt);
    this.attempt++;
    return Math.max(500, Math.random() * ceiling);
  }

  private sleep(ms: number): Promise<void> {
    return new Promise((resolve) => {
      const timer = window.setTimeout(done, ms);
      const self = this;
      function done() {
        clearTimeout(timer);
        self.wakeUp = null;
        resolve();
      }
      this.wakeUp = done;
    });
  }

  private describe(e: unknown): string {
    const reason = this.abortReason(e);
    if (reason) return reason.message;
    if (e instanceof HttpError) {
      if (e.status === 401) return 'HTTP 401 — unauthorized';
      if (e.status === 429) return 'HTTP 429 — too many connections for this user';
      return e.message;
    }
    return e instanceof Error ? e.message : String(e);
  }

  private abortReason(e: unknown): Error | null {
    if (e instanceof WatchdogTimeout) return e;
    const signal = this.abort?.signal;
    if (signal?.aborted && signal.reason instanceof Error) return signal.reason;
    if (e instanceof DOMException && e.name === 'AbortError') return new Error('aborted');
    return null;
  }
}

// Parser theo đúng spec text/event-stream: hỗ trợ \n, \r\n, \r; nhiều dòng data nối bằng \n;
// bỏ đúng 1 dấu cách sau dấu ":"; dòng bắt đầu bằng ":" là comment (heartbeat).
export class SseParser {
  private buffer = '';
  private id: string | null = null;
  private name = '';
  private data: string[] = [];

  constructor(
    private readonly onEvent: (event: SseEvent) => void,
    private readonly onComment: (text: string) => void,
  ) {}

  feed(chunk: string): void {
    this.buffer += chunk;
    let match: RegExpExecArray | null;
    const lineEnd = /\r\n|\r|\n/g;
    let consumed = 0;
    while ((match = lineEnd.exec(this.buffer)) !== null) {
      // "\r" ở cuối buffer có thể là nửa đầu của "\r\n" — đợi chunk sau.
      if (match[0] === '\r' && match.index === this.buffer.length - 1) break;
      this.line(this.buffer.slice(consumed, match.index));
      consumed = match.index + match[0].length;
    }
    this.buffer = this.buffer.slice(consumed);
  }

  private line(line: string): void {
    if (line === '') {
      this.dispatch();
      return;
    }
    if (line.startsWith(':')) {
      this.onComment(line.slice(1).trim());
      return;
    }
    const colon = line.indexOf(':');
    const field = colon === -1 ? line : line.slice(0, colon);
    let value = colon === -1 ? '' : line.slice(colon + 1);
    if (value.startsWith(' ')) value = value.slice(1);

    if (field === 'data') this.data.push(value);
    else if (field === 'event') this.name = value;
    else if (field === 'id' && !value.includes('\0')) this.id = value;
  }

  private dispatch(): void {
    if (this.data.length > 0) {
      this.onEvent({ id: this.id, name: this.name || 'message', data: this.data.join('\n') });
    }
    this.name = '';
    this.data = [];
  }
}
