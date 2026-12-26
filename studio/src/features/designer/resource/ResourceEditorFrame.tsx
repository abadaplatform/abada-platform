import React, { useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { m } from 'motion/react';
import { Redo2, Save, Undo2, X } from 'lucide-react';
import { isEditableTarget, undoShortcut } from '@/lib/history/shortcuts';
import { backdrop, modal, useMotionVariants } from '@/lib/motion';
import { ToolButton } from '../DesignerControls';

interface ResourceEditorFrameProps {
  label: string;
  icon: React.ReactNode;
  /** The name, usually an input. */
  title: React.ReactNode;
  location: string;
  dirty: boolean;
  history: { undo: () => void; redo: () => void; canUndo: boolean; canRedo: boolean };
  saveLabel: string;
  /** Why saving is not possible yet, or null. */
  blocked: string | null;
  /** Saves; a rejection keeps the editor open and shows its message. */
  onSave: () => Promise<void>;
  onClose: () => void;
  /** Shown in the footer when there is no save problem to report. */
  status: React.ReactNode;
  controls?: React.ReactNode;
  children: React.ReactNode;
}

/** The window of a resource editor: header, guarded close, save with its error, and the keyboard. */
export const ResourceEditorFrame: React.FC<ResourceEditorFrameProps> = ({
  label, icon, title, location, dirty, history, saveLabel, blocked, onSave, onClose, status, controls, children,
}) => {
  const [closing, setClosing] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);
  const panelVariants = useMotionVariants(modal);
  const backdropVariants = useMotionVariants(backdrop);

  const requestClose = () => { if (dirty) setClosing(true); else onClose(); };
  const save = async () => {
    if (saving) return;
    if (blocked) {
      setSaveError(blocked);
      return;
    }
    setSaving(true);
    setSaveError(null);
    try {
      await onSave();
    } catch (reason) {
      setSaveError(reason instanceof Error ? reason.message : String(reason));
      setSaving(false);
    }
  };

  const onKeyRef = useRef<(event: KeyboardEvent) => void>(() => undefined);
  useEffect(() => {
    onKeyRef.current = (event) => {
      const shortcut = undoShortcut(event);
      if (event.key === 'Escape') {
        if (closing) setClosing(false); else requestClose();
      } else if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 's') {
        void save();
      } else if (shortcut && !isEditableTarget(event.target)) {
        if (shortcut === 'undo') history.undo(); else history.redo();
      } else {
        return;
      }
      event.preventDefault();
      event.stopPropagation();
    };
  });
  useEffect(() => {
    const listener = (event: KeyboardEvent) => onKeyRef.current(event);
    window.addEventListener('keydown', listener, true);
    return () => window.removeEventListener('keydown', listener, true);
  }, []);

  return createPortal(
    <m.div variants={backdropVariants} initial="initial" animate="enter"
      className="fixed inset-0 z-[var(--elevation-drawer)] bg-black/70 p-2 sm:p-4"
      onMouseDown={(event) => { if (event.target === event.currentTarget) requestClose(); }}>
      <m.div variants={panelVariants} role="dialog" aria-modal="true" aria-label={label}
        className="mx-auto flex h-full max-w-[1400px] flex-col overflow-hidden rounded-xl border border-hairline bg-charcoal shadow-2xl">
        <header className="flex flex-wrap items-center gap-2 border-b border-hairline bg-mocha-deep px-3 py-2">
          {icon}
          {title}
          {dirty && <span className="h-1.5 w-1.5 rounded-full bg-saffron" title="Unsaved changes" aria-label="Unsaved changes" />}
          <span className="hidden font-mono text-[11px] text-sand-dim md:inline">{location}</span>
          <span className="flex-1" />
          <ToolButton label="Undo (⌘Z)" onClick={history.undo} disabled={!history.canUndo} large><Undo2 className="h-3.5 w-3.5" /></ToolButton>
          <ToolButton label="Redo (⇧⌘Z)" onClick={history.redo} disabled={!history.canRedo} large><Redo2 className="h-3.5 w-3.5" /></ToolButton>
          {controls}
          <button type="button" onClick={requestClose}
            className="flex h-7 items-center gap-1.5 rounded-md px-2.5 text-[12px] text-sand hover:bg-mocha hover:text-linen">
            <X className="h-3.5 w-3.5" /> Close <kbd className="rounded border border-hairline-strong px-1 font-mono text-[10px]">Esc</kbd>
          </button>
          <button type="button" onClick={() => void save()} disabled={saving}
            className="flex h-7 items-center gap-1.5 rounded-md bg-mineral-teal px-3 text-[12px] font-semibold text-charcoal hover:bg-mineral-teal-bright disabled:opacity-50">
            <Save className="h-3.5 w-3.5" /> {saving ? 'Saving…' : saveLabel}
          </button>
        </header>
        {closing && (
          <div role="alertdialog" aria-label="Unsaved changes"
            className="flex flex-wrap items-center gap-2 border-b border-saffron/35 bg-saffron/10 px-3 py-2 text-[12px] text-saffron">
            <span className="min-w-0 flex-1 basis-64"><strong className="font-semibold">Unsaved changes.</strong> Close without saving them?</span>
            <button autoFocus type="button" onClick={() => setClosing(false)}
              className="h-7 rounded-md border border-hairline bg-mocha px-2.5 text-linen hover:bg-mocha-hover">Keep editing</button>
            <button type="button" onClick={onClose}
              className="h-7 rounded-md border border-desert-rose/50 bg-desert-rose/10 px-2.5 text-desert-rose hover:bg-desert-rose/20">Discard changes</button>
          </div>
        )}
        <div className="min-h-0 flex-1">{children}</div>
        <footer aria-live="polite" className="border-t border-hairline bg-mocha-deep px-3 py-1.5 text-[11.5px] text-sand">
          {saveError ? <span className="text-desert-rose">Not saved: {saveError}</span> : status}
        </footer>
      </m.div>
    </m.div>,
    document.body,
  );
};
