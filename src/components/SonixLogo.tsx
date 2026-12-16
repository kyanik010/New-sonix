import React from 'react';

export const SonixLogo: React.FC<{ compact?: boolean }> = ({ compact = false }) => {
  return (
    <div className="flex items-center gap-2.5 select-none whitespace-nowrap shrink-0">
      <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-[var(--sonix-accent)] text-slate-950">
        <svg viewBox="0 0 32 32" className="h-5 w-5" fill="none" aria-hidden="true">
          <path
            d="M7 10.5C7 8.567 8.567 7 10.5 7h11a1.5 1.5 0 0 1 0 3H11a1 1 0 0 0-1 1v2.2a1 1 0 0 0 1 1h10.5A3.5 3.5 0 0 1 25 17.7v3.8A3.5 3.5 0 0 1 21.5 25h-11a1.5 1.5 0 0 1 0-3H21a1 1 0 0 0 1-1v-2.8a1 1 0 0 0-1-1H10.5A3.5 3.5 0 0 1 7 13.7v-3.2Z"
            fill="currentColor"
          />
          <circle cx="24" cy="8.5" r="2.2" fill="#FFFFFF" />
        </svg>
      </div>
      {!compact && (
        <div className="flex items-baseline gap-1.5 leading-none">
          <span className="text-lg font-extrabold tracking-tight text-white">SONIX</span>
          <span className="text-xs font-extrabold tracking-widest accent-text">SPORTS</span>
        </div>
      )}
    </div>
  );
};
