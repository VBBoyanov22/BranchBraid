import { useEffect, useLayoutEffect, useRef, useSyncExternalStore } from "react";

const navigationEvent = "branchbraid:navigate";
const appPaths = new Set(["/", "/workspace", "/account", "/connect-repository", "/indexing", "/repository-map", "/overview", "/change-review", "/api-impact", "/code-search", "/assistant", "/evaluation", "/hotspots", "/source-evidence", "/verify-email", "/login", "/register"]);
let restorePosition = false;

export function appPath(path: string) {
  return path.replace(/\/$/, "") || "/";
}

function route() {
  return window.location.pathname + window.location.search;
}

function subscribe(listener: () => void) {
  function popState() {
    restorePosition = true;
    listener();
  }
  window.addEventListener("popstate", popState);
  window.addEventListener(navigationEvent, listener);
  return () => {
    window.removeEventListener("popstate", popState);
    window.removeEventListener(navigationEvent, listener);
  };
}

export function navigate(href: string, replace = false) {
  const next = new URL(href, window.location.href);
  if (next.origin !== window.location.origin || !appPaths.has(appPath(next.pathname))) {
    if (replace) window.location.replace(next);
    else window.location.assign(next);
    return;
  }
  if (next.href === window.location.href) return;
  if (!replace) {
    window.history.replaceState({ ...window.history.state, branchBraidScroll: window.scrollY }, "");
  }
  restorePosition = false;
  window.history[replace ? "replaceState" : "pushState"](null, "", next);
  window.dispatchEvent(new Event(navigationEvent));
}

export function useAppRoute() {
  const current = useSyncExternalStore(subscribe, route);
  const previous = useRef(current);

  useEffect(() => {
    function followLink(event: MouseEvent) {
      if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey
          || !(event.target instanceof Element)) return;
      const link = event.target.closest("a[href]");
      if (!(link instanceof HTMLAnchorElement) || (link.target && link.target !== "_self")
          || link.hasAttribute("download")) return;
      const next = new URL(link.href);
      if (next.origin !== window.location.origin || !appPaths.has(appPath(next.pathname))) return;
      if (next.pathname + next.search === route()) {
        // Leave fragment navigation native, including in-page keyboard focus.
        if (!next.hash && !window.location.hash && next.href === window.location.href) event.preventDefault();
        return;
      }
      event.preventDefault();
      navigate(next.href);
    }

    document.addEventListener("click", followLink);
    return () => document.removeEventListener("click", followLink);
  }, []);

  useLayoutEffect(() => {
    if (previous.current === current) return;
    previous.current = current;

    const page = document.querySelector<HTMLElement>(".route-content");
    const main = page?.querySelector<HTMLElement>("main:not(.workspace-session-feedback)");
    const focusTarget = main ?? page;
    if (focusTarget) {
      focusTarget.tabIndex = -1;
      focusTarget.focus({ preventScroll: true });
    }

    const saved = window.history.state?.branchBraidScroll;
    const hash = window.location.hash;
    const anchor = hash && document.getElementById(hash.slice(1));
    if (restorePosition && typeof saved === "number") {
      window.scrollTo({ top: saved, behavior: "instant" });
    } else if (anchor) {
      anchor.scrollIntoView({ behavior: "instant" });
    } else {
      window.scrollTo({ top: 0, behavior: "instant" });
    }
  }, [current]);

  return current;
}
