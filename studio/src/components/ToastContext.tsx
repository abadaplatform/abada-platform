import React, { createContext, useContext, useState, useCallback, ReactNode } from 'react';
import { AlertCircle, CheckCircle, Info, X, AlertTriangle } from 'lucide-react';
import type { Emphasis, SoundName } from 'cuelume';
import { AnimatePresence, m } from 'motion/react';
import { playCue } from '@/lib/sound';
import { toast as toastVariants, useMotionVariants } from '@/lib/motion';

export type ToastType = 'info' | 'success' | 'warning' | 'error';

/** One thing to do about what the toast reports; choosing it closes the toast. */
export interface ToastAction {
  label: string;
  onSelect: () => void;
}

export interface ToastMessage {
  id: string;
  type: ToastType;
  title: string;
  message?: string;
  action?: ToastAction;
}

/** The cue a toast plays for what it reports. Routine toasts stay subtle. */
const TOAST_CUES: Record<ToastType, SoundName> = {
  info: 'ready',
  success: 'success',
  warning: 'warning',
  error: 'error',
};

export interface ToastOptions {
  /** How much the reported outcome matters; `strong` for deploys and publishes. */
  emphasis?: Emphasis;
  /** A toast with an action stays longer, so there is time to reach it. */
  action?: ToastAction;
}

interface ToastContextValue {
  showToast: (type: ToastType, title: string, message?: string, options?: ToastOptions) => void;
  removeToast: (id: string) => void;
}

const ToastContext = createContext<ToastContextValue | undefined>(undefined);

export const ToastProvider: React.FC<{ children: ReactNode }> = ({ children }) => {
  const [toasts, setToasts] = useState<ToastMessage[]>([]);
  const variants = useMotionVariants(toastVariants);

  const showToast = useCallback((type: ToastType, title: string, message?: string, options?: ToastOptions) => {
    playCue(TOAST_CUES[type], { emphasis: options?.emphasis ?? 'subtle' });
    const id = `toast-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
    setToasts((prev) => [...prev, { id, type, title, message, action: options?.action }]);
    setTimeout(() => {
      setToasts((prev) => prev.filter((t) => t.id !== id));
    }, options?.action ? 10_000 : 4000);
  }, []);

  const removeToast = useCallback((id: string) => {
    setToasts((prev) => prev.filter((t) => t.id !== id));
  }, []);

  return (
    <ToastContext.Provider value={{ showToast, removeToast }}>
      {children}
      <div className="fixed bottom-4 right-4 z-50 flex flex-col gap-2 max-w-sm w-full pointer-events-none">
        <AnimatePresence initial={false}>
        {toasts.map((toast) => (
          <m.div
            key={toast.id}
            variants={variants}
            initial="initial"
            animate="enter"
            exit="exit"
            className={`pointer-events-auto flex items-start gap-3 rounded-xl border p-3.5 shadow-xl ${
              toast.type === 'error'
                ? 'border-desert-rose/50 bg-[#2B1B18] text-linen'
                : toast.type === 'success'
                ? 'border-mineral-teal/50 bg-[#162724] text-linen'
                : toast.type === 'warning'
                ? 'border-saffron/50 bg-[#29221B] text-linen'
                : 'border-hairline bg-mocha text-linen'
            }`}
          >
            <div className="mt-0.5 shrink-0">
              {toast.type === 'error' && <AlertCircle className="h-5 w-5 text-desert-rose" />}
              {toast.type === 'success' && <CheckCircle className="h-5 w-5 text-mineral-teal" />}
              {toast.type === 'warning' && <AlertTriangle className="h-5 w-5 text-saffron" />}
              {toast.type === 'info' && <Info className="h-5 w-5 text-mineral-teal" />}
            </div>
            <div className="flex-1 min-w-0">
              <h4 className="text-xs font-semibold">{toast.title}</h4>
              {toast.message && <p className="text-[11px] text-sand mt-0.5 leading-snug">{toast.message}</p>}
              {toast.action && (
                <button type="button" onClick={() => { toast.action?.onSelect(); removeToast(toast.id); }}
                  className="mt-1.5 text-[11px] font-semibold text-saffron hover:underline">
                  {toast.action.label}
                </button>
              )}
            </div>
            <button
              type="button"
              data-cuelume-close
              data-cuelume-emphasis="subtle"
              onClick={() => removeToast(toast.id)}
              className="text-sand hover:text-linen transition-colors p-0.5"
            >
              <X className="h-4 w-4" />
            </button>
          </m.div>
        ))}
        </AnimatePresence>
      </div>
    </ToastContext.Provider>
  );
};

export const useToast = (): ToastContextValue => {
  const context = useContext(ToastContext);
  if (!context) {
    throw new Error('useToast must be used within a ToastProvider');
  }
  return context;
};
