import { useEffect, useRef } from "react";
import { useResolvedTheme } from "./theme";

type Turnstile = {
  render: (
    container: HTMLElement,
    options: {
      sitekey: string;
      action: string;
      size: "compact";
      theme: "light" | "dark";
      callback: (token: string) => void;
      "expired-callback": () => void;
      "error-callback": () => void;
    },
  ) => string;
  remove: (id: string) => void;
};

const scriptUrl = "https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit";
let scriptLoading: Promise<Turnstile> | undefined;

function loadTurnstile(): Promise<Turnstile> {
  if (scriptLoading) return scriptLoading;
  scriptLoading = new Promise<Turnstile>((resolve, reject) => {
    const script = document.createElement("script");
    script.src = scriptUrl;
    script.async = true;
    script.onload = () => {
      const { turnstile } = window as Window & { turnstile?: Turnstile };
      if (turnstile) resolve(turnstile);
      else reject(new Error("CAPTCHA could not load"));
    };
    script.onerror = () => reject(new Error("CAPTCHA could not load"));
    document.head.append(script);
  }).catch((error) => {
    scriptLoading = undefined;
    throw error;
  });
  return scriptLoading;
}

export function RegistrationCaptcha({
  siteKey,
  onToken,
  onError,
}: {
  siteKey: string;
  onToken: (token: string) => void;
  onError: (failed: boolean) => void;
}) {
  const theme = useResolvedTheme();
  const container = useRef<HTMLDivElement>(null);

  useEffect(() => {
    onToken("");
    let active = true;
    let dispose: (() => void) | undefined;
    loadTurnstile().then((turnstile) => {
      if (!active || !container.current) return;
      const id = turnstile.render(container.current, {
        sitekey: siteKey,
        action: "register",
        size: "compact",
        theme,
        callback: (token) => {
          if (!active) return;
          onError(false);
          onToken(token);
        },
        "expired-callback": () => { if (active) onToken(""); },
        "error-callback": () => {
          if (!active) return;
          onToken("");
          onError(true);
        },
      });
      dispose = () => turnstile.remove(id);
    }).catch(() => { if (active) onError(true); });
    return () => {
      active = false;
      dispose?.();
    };
  }, [siteKey, onToken, onError, theme]);

  return <div ref={container} className="auth-captcha-widget" aria-label="CAPTCHA challenge" />;
}
