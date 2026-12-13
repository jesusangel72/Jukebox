import { useEffect, useRef, useState } from "react";

export type ServerEvent = { v: number; type: string; epoch: string; seq: number; ts: number; data: unknown };

/**
 * WebSocket de eventos con reconexión (backoff exponencial con jitter, 1 s → 30 s).
 * Si el `epoch` cambia o `seq` salta, llama a `onResync` para que el consumidor vuelva a pedir /state.
 */
export function useEvents(path: string, enabled: boolean, onResync: () => void, onEvent?: (e: ServerEvent) => void) {
  const [connected, setConnected] = useState(false);
  const [events, setEvents] = useState<ServerEvent[]>([]);
  const resync = useRef(onResync);
  resync.current = onResync;
  const handler = useRef(onEvent);
  handler.current = onEvent;

  useEffect(() => {
    if (!enabled) return;
    let ws: WebSocket | null = null;
    let timer: number | undefined;
    let attempt = 0;
    let closed = false;
    let epoch = "";
    let seq = -1;

    const open = () => {
      ws = new WebSocket(`${location.protocol === "https:" ? "wss" : "ws"}://${location.host}${path}`);
      ws.onmessage = (m) => {
        const e: ServerEvent = JSON.parse(m.data);
        if (e.type === "hello") {
          if (e.epoch !== epoch || e.seq !== seq) resync.current();
          epoch = e.epoch;
          seq = e.seq;
          attempt = 0;
          setConnected(true);
          return;
        }
        if (e.epoch !== epoch || e.seq !== seq + 1) resync.current();
        epoch = e.epoch;
        seq = e.seq;
        setEvents((prev) => [e, ...prev].slice(0, 20));
        handler.current?.(e);
      };
      ws.onclose = () => {
        setConnected(false);
        if (closed) return;
        const delay = Math.min(30_000, 1000 * 2 ** attempt++) * (0.5 + Math.random() / 2);
        timer = window.setTimeout(open, delay);
      };
    };
    open();
    const onVisible = () => document.visibilityState === "visible" && ws?.readyState === WebSocket.CLOSED && open();
    document.addEventListener("visibilitychange", onVisible);
    return () => {
      closed = true;
      clearTimeout(timer);
      document.removeEventListener("visibilitychange", onVisible);
      ws?.close();
    };
  }, [path, enabled]);

  return { connected, events };
}
