import { ref } from 'vue';
import { defineStore } from 'pinia';
import type { LogEntry } from '@/api/types';

export interface RealtimeMessage {
  type: string;
  timestamp: string;
  payload: Record<string, unknown>;
}

type EventListener = (msg: RealtimeMessage) => void;

export const useRealtimeStore = defineStore('realtime', () => {
  const connected = ref(false);
  const liveLogs = ref<LogEntry[]>([]);

  let socket: WebSocket | null = null;
  let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  let shouldStayConnected = false;
  const listeners = new Set<EventListener>();

  function subscribe(fn: EventListener): () => void {
    listeners.add(fn);
    return () => listeners.delete(fn);
  }

  function connect(): void {
    if (typeof window === 'undefined' || typeof WebSocket === 'undefined') {
      return;
    }
    shouldStayConnected = true;
    if (socket && (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING)) {
      return;
    }

    const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const url = `${proto}//${window.location.host}/ws`;
    const ws = new WebSocket(url);
    socket = ws;

    ws.onopen = () => {
      connected.value = true;
    };

    ws.onmessage = (event) => {
      try {
        const parsed = JSON.parse(String(event.data)) as RealtimeMessage;
        if (parsed.type === 'LOG_LINE' && parsed.payload) {
          const entry = parsed.payload as unknown as LogEntry;
          liveLogs.value = [entry, ...liveLogs.value].slice(0, 500);
        }
        for (const fn of listeners) {
          fn(parsed);
        }
      } catch {
        // Ignore malformed frame
      }
    };

    ws.onclose = () => {
      connected.value = false;
      socket = null;
      if (shouldStayConnected) {
        reconnectTimer = setTimeout(() => connect(), 3000);
      }
    };

    ws.onerror = () => {
      connected.value = false;
    };
  }

  function disconnect(): void {
    shouldStayConnected = false;
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    if (socket) {
      socket.close();
      socket = null;
    }
    connected.value = false;
  }

  function seedLogs(entries: LogEntry[]): void {
    liveLogs.value = entries.slice(0, 500);
  }

  return {
    connected,
    liveLogs,
    subscribe,
    connect,
    disconnect,
    seedLogs,
  };
});
