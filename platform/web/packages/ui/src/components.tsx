import { createContext, forwardRef, useCallback, useContext, useEffect, useId, useRef, useState } from "react";
import type { ButtonHTMLAttributes, InputHTMLAttributes, ReactNode } from "react";
import { AlertCircle, CheckCircle2, X } from "lucide-react";
import "./ripple";

/* ---------------------------------------------------------------- Button */
type Variant = "primary" | "tonal" | "secondary" | "ghost" | "danger";
interface ButtonProps extends ButtonHTMLAttributes<HTMLButtonElement> {
  variant?: Variant;
  size?: "md" | "sm";
  icon?: ReactNode;
  loading?: boolean;
  block?: boolean;
}

export function Button({ variant = "secondary", size = "md", icon, loading, block, children, className = "", disabled, ...rest }: ButtonProps) {
  const cls = ["btn", `btn-${variant}`, size === "sm" && "btn-sm", !children && "btn-icon", block && "btn-block", className]
    .filter(Boolean)
    .join(" ");
  return (
    <button className={cls} disabled={disabled || loading} {...rest}>
      {loading ? <span className="spinner" /> : icon}
      {children}
    </button>
  );
}

/* ---------------------------------------------------------------- Input / Field */
interface InputProps extends InputHTMLAttributes<HTMLInputElement> {
  icon?: ReactNode;
}
export const Input = forwardRef<HTMLInputElement, InputProps>(function Input({ icon, className = "", ...rest }, ref) {
  const input = <input ref={ref} className={`input ${className}`} {...rest} />;
  return icon ? <div className="input-wrap">{icon}{input}</div> : input;
});

export function Field({ label, hint, error, children }: { label: string; hint?: ReactNode; error?: string | null; children: (id: string) => ReactNode }) {
  const id = useId();
  return (
    <div className="field">
      <label htmlFor={id}>{label}</label>
      {children(id)}
      {error ? <div className="error">{error}</div> : hint ? <div className="hint">{hint}</div> : null}
    </div>
  );
}

/* ---------------------------------------------------------------- Card */
export function Card({ title, icon, actions, children, pad = false, className = "" }: {
  title?: ReactNode; icon?: ReactNode; actions?: ReactNode; children: ReactNode; pad?: boolean; className?: string;
}) {
  return (
    <section className={`card ${className}`}>
      {title && (
        <div className="card-head">
          <h2>{icon && <span className="card-icon">{icon}</span>}{title}</h2>
          {actions}
        </div>
      )}
      <div className={title ? "card-body" : pad ? "card-pad" : ""}>{children}</div>
    </section>
  );
}

/* ---------------------------------------------------------------- Badge / Dot / Meter / Spinner */
export type Tone = "ok" | "warn" | "bad" | "neutral" | "accent";
export const Badge = ({ tone = "neutral", children }: { tone?: Tone; children: ReactNode }) => (
  <span className={`badge badge-${tone}`}>{children}</span>
);
export const Dot = ({ tone }: { tone: Tone }) => <span className={`dot dot-${tone}`} />;

export function Meter({ value, warnAt = 80, badAt = 92 }: { value: number; warnAt?: number; badAt?: number }) {
  const tone = value >= badAt ? "bad" : value >= warnAt ? "warn" : "";
  return (
    <div className={`meter ${tone}`} role="progressbar" aria-valuenow={Math.round(value)} aria-valuemin={0} aria-valuemax={100}>
      <div style={{ width: `${Math.min(100, Math.max(0, value))}%` }} />
    </div>
  );
}

export const Spinner = ({ large }: { large?: boolean }) => <span className={`spinner ${large ? "lg" : ""}`} />;
export const FullSpinner = () => <div className="center-screen"><Spinner large /></div>;
/** Page-level loading state: the shape-morphing indicator, shown only if loading takes a moment. */
export const Loading = ({ label }: { label?: string }) => <div className="loading-block" role="status"><Spinner large />{label && <span>{label}</span>}</div>;

export function Empty({ icon, title, text, action }: { icon: ReactNode; title: string; text?: ReactNode; action?: ReactNode }) {
  return (
    <div className="empty">
      <div className="icon">{icon}</div>
      <h3>{title}</h3>
      {text && <div className="small">{text}</div>}
      {action && <div style={{ marginTop: 10 }}>{action}</div>}
    </div>
  );
}

export function Alert({ tone = "bad", children }: { tone?: "bad" | "warn" | "ok" | "info"; children: ReactNode }) {
  return (
    <div className={`alert alert-${tone}`}>
      {tone === "ok" ? <CheckCircle2 size={16} /> : <AlertCircle size={16} />}
      <div>{children}</div>
    </div>
  );
}

/* ---------------------------------------------------------------- presence (exit animations) */
const reducedMotion = () => typeof matchMedia === "function" && matchMedia("(prefers-reduced-motion: reduce)").matches;

/** Keeps something on screen a moment after it closes, so it can animate out (`closing` is true meanwhile). */
export function usePresence(open: boolean, ms = 200): { mounted: boolean; closing: boolean } {
  const [mounted, setMounted] = useState(open);
  useEffect(() => {
    if (open) { setMounted(true); return; }
    const t = setTimeout(() => setMounted(false), reducedMotion() ? 0 : ms);
    return () => clearTimeout(t);
  }, [open, ms]);
  return { mounted: open || mounted, closing: !open && mounted };
}

/* ---------------------------------------------------------------- Dialog */
export function Dialog({ open, title, onClose, children, footer, wide }: {
  open: boolean; title: ReactNode; onClose: () => void; children: ReactNode; footer?: ReactNode; wide?: boolean;
}) {
  const { mounted, closing } = usePresence(open, 220);
  // while it slides out, keep showing what it showed last (the caller may already have cleared its data)
  const last = useRef({ title, children, footer });
  if (open) last.current = { title, children, footer };
  const shown = last.current;
  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => e.key === "Escape" && onClose();
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open, onClose]);
  if (!mounted) return null;
  return (
    <div className={`overlay ${closing ? "closing" : ""}`} onMouseDown={(e) => !closing && e.target === e.currentTarget && onClose()}>
      <div className={`dialog ${wide ? "wide" : ""}`} role="dialog" aria-modal="true">
        <div className="dialog-head">
          <h2>{shown.title}</h2>
          <Button variant="ghost" size="sm" icon={<X size={18} />} onClick={onClose} aria-label="Schließen" />
        </div>
        <div className="dialog-body">{shown.children}</div>
        {shown.footer && <div className="dialog-foot">{shown.footer}</div>}
      </div>
    </div>
  );
}

/* ---------------------------------------------------------------- Toasts */
/** A button in the message, e.g. "Rückgängig". The message then stays longer and goes away with the click. */
interface ToastAction { label: string; run: () => void }
interface ToastItem { id: number; tone: "ok" | "bad"; text: string; action?: ToastAction; leaving?: boolean }
const ToastCtx = createContext<(tone: "ok" | "bad", text: string, action?: ToastAction) => void>(() => {});
export const useToast = () => useContext(ToastCtx);

export function ToastProvider({ children }: { children: ReactNode }) {
  const [items, setItems] = useState<ToastItem[]>([]);
  const push = useCallback((tone: "ok" | "bad", text: string, action?: ToastAction) => {
    const id = Date.now() + Math.random();
    setItems((xs) => [...xs, { id, tone, text, action }]);
    const life = action ? 9000 : tone === "bad" ? 6000 : 3500;
    setTimeout(() => setItems((xs) => xs.map((x) => (x.id === id ? { ...x, leaving: true } : x))), life - 220);
    setTimeout(() => setItems((xs) => xs.filter((x) => x.id !== id)), life);
  }, []);
  return (
    <ToastCtx.Provider value={push}>
      {children}
      <div className="toasts" aria-live="polite">
        {items.map((t) => (
          <div key={t.id} className={`toast toast-${t.tone} ${t.leaving ? "leaving" : ""}`}>
            {t.tone === "ok" ? <CheckCircle2 size={18} /> : <AlertCircle size={18} />}
            <div>{t.text}</div>
            {t.action && <button type="button" onClick={() => { setItems((xs) => xs.filter((x) => x.id !== t.id)); t.action!.run(); }}>{t.action.label}</button>}
          </div>
        ))}
      </div>
    </ToastCtx.Provider>
  );
}

/* ---------------------------------------------------------------- Sparkline */
export function Sparkline({ values, max, height = 44, color = "var(--accent)" }: { values: (number | null)[]; max?: number; height?: number; color?: string }) {
  const id = useId().replace(/:/g, "");
  const pts = values.map((v) => (v == null ? 0 : v));
  if (pts.length < 2) return <div style={{ height }} />;
  const top = max ?? Math.max(1, ...pts) * 1.15;
  const w = 100;
  const step = w / (pts.length - 1);
  const xy = pts.map((v, i) => [i * step, height - (Math.min(v, top) / top) * (height - 4) - 2] as const);
  const line = xy.map(([x, y], i) => `${i ? "L" : "M"}${x.toFixed(2)},${y.toFixed(2)}`).join(" ");
  const area = `${line} L${w},${height} L0,${height} Z`;
  return (
    <svg viewBox={`0 0 ${w} ${height}`} preserveAspectRatio="none" width="100%" height={height} aria-hidden="true">
      <defs>
        <linearGradient id={`g${id}`} x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stopColor={color} stopOpacity="0.28" />
          <stop offset="100%" stopColor={color} stopOpacity="0" />
        </linearGradient>
      </defs>
      <path d={area} fill={`url(#g${id})`} />
      <path d={line} fill="none" stroke={color} strokeWidth="1.8" vectorEffect="non-scaling-stroke" strokeLinejoin="round" />
    </svg>
  );
}

/* ---------------------------------------------------------------- hooks */
/** Poll `fn` every `ms` while the tab is visible. */
export function usePoll<T>(fn: () => Promise<T>, ms: number, deps: unknown[] = []) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    let alive = true;
    let timer: ReturnType<typeof setTimeout>;
    const tick = async () => {
      if (document.visibilityState === "visible") {
        try {
          const d = await fn();
          if (alive) { setData(d); setError(null); }
        } catch (e) {
          if (alive) setError((e as Error).message);
        }
      }
      if (alive) timer = setTimeout(tick, ms);
    };
    tick();
    return () => { alive = false; clearTimeout(timer); };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, deps);
  return { data, error, setData };
}
