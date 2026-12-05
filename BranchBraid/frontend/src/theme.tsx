import { useSyncExternalStore } from "react";
import "./theme.css";

type Theme = "light" | "dark";
type Preference = Theme | "system";

const key = "branchbraid-theme";
const system = window.matchMedia("(prefers-color-scheme: dark)");
const root = document.documentElement;

function readPreference(): Preference {
  const preference = root.dataset.themePreference;
  return preference === "dark" || preference === "light" ? preference : "system";
}

function apply(preference: Preference) {
  root.dataset.themePreference = preference;
  root.dataset.theme = preference === "system" ? (system.matches ? "dark" : "light") : preference;
  const icon = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
  if (icon) icon.href = root.dataset.theme === "dark" ? "/mark-on-dark.svg" : "/mark.svg";
  window.dispatchEvent(new Event(key));
}

system.addEventListener("change", () => {
  if (readPreference() === "system") apply("system");
});
window.addEventListener("storage", (event) => {
  if (event.key !== key && event.key !== null) return;
  apply(event.newValue === "light" || event.newValue === "dark" ? event.newValue : "system");
});

function subscribe(listener: () => void) {
  window.addEventListener(key, listener);
  return () => window.removeEventListener(key, listener);
}

export function useResolvedTheme() {
  return useSyncExternalStore(subscribe, () => root.dataset.theme === "dark" ? "dark" : "light");
}

function chooseTheme(theme: Theme) {
  try {
    localStorage.setItem(key, theme);
  } catch {
    // The current page can still change its appearance when storage is unavailable.
  }
  apply(theme);
}

export function ThemePicker() {
  const theme = useResolvedTheme();

  return (
    <div className="theme-picker" role="group" aria-label="Color theme" data-theme={theme}>
      <button type="button" aria-label="Light mode" title="Light mode" aria-pressed={theme === "light"}
        onClick={() => chooseTheme("light")}>
        <svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor"
          strokeWidth="1.7" strokeLinecap="round" aria-hidden="true">
          <circle cx="12" cy="12" r="4" />
          <path d="M12 2v2m0 16v2M2 12h2m16 0h2M4.93 4.93l1.42 1.42m11.3 11.3 1.42 1.42m0-14.14-1.42 1.42m-11.3 11.3-1.42 1.42" />
        </svg>
      </button>
      <button type="button" aria-label="Dark mode" title="Dark mode" aria-pressed={theme === "dark"}
        onClick={() => chooseTheme("dark")}>
        <svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor"
          strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
          <path d="M20.9 13.35A9 9 0 0 1 10.65 3.1a9 9 0 1 0 10.25 10.25Z" />
        </svg>
      </button>
    </div>
  );
}

export function ThemeWordmark({ className }: { className?: string }) {
  const theme = useResolvedTheme();
  return <img className={className} src={theme === "dark" ? "/branchbraid-on-dark.svg" : "/branchbraid.svg"}
    width="378" height="68" alt="BranchBraid" />;
}
