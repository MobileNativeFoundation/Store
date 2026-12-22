export const themePreferences = ["light", "dark", "system"] as const;

export type ThemePreference = (typeof themePreferences)[number];

export const THEME_STORAGE_KEY = "store-docs-theme";
export const SIDEBAR_STORAGE_KEY = "store-docs-sidebar";

const THEME_EVENT = "store-docs-theme-change";
const DARK_QUERY = "(prefers-color-scheme: dark)";

/** Holds the choice for this page when the browser blocks storage. */
let unsavedPreference: ThemePreference | null = null;

/**
 * Runs while the browser parses <head>, so the saved theme and sidebar state
 * apply before the first paint. Storage access throws when a browser blocks it.
 */
export const preferenceScript = `(function(){
var root=document.documentElement,theme=null,sidebar=null;
try{theme=localStorage.getItem("${THEME_STORAGE_KEY}");sidebar=localStorage.getItem("${SIDEBAR_STORAGE_KEY}")}catch(error){}
var dark=theme==="dark"||(theme!=="light"&&matchMedia("${DARK_QUERY}").matches);
root.dataset.theme=dark?"dark":"light";
if(sidebar==="collapsed")root.dataset.sidebar="collapsed";
})()`;

export function readThemePreference(): ThemePreference {
  if (unsavedPreference) return unsavedPreference;
  const stored = readStorage(THEME_STORAGE_KEY);
  return stored === "light" || stored === "dark" ? stored : "system";
}

export function saveThemePreference(preference: ThemePreference) {
  unsavedPreference = writeStorage(THEME_STORAGE_KEY, preference) ? null : preference;
  applyTheme(preference);
  window.dispatchEvent(new Event(THEME_EVENT));
}

/** Follows changes from another switch, another tab, and the operating system. */
export function subscribeToTheme(onChange: () => void): () => void {
  const systemTheme = window.matchMedia(DARK_QUERY);

  function handleStorage(event: StorageEvent) {
    if (event.key !== THEME_STORAGE_KEY && event.key !== null) return;
    applyTheme(readThemePreference());
    onChange();
  }

  function handleSystemChange() {
    applyTheme(readThemePreference());
  }

  window.addEventListener("storage", handleStorage);
  window.addEventListener(THEME_EVENT, onChange);
  systemTheme.addEventListener("change", handleSystemChange);

  return () => {
    window.removeEventListener("storage", handleStorage);
    window.removeEventListener(THEME_EVENT, onChange);
    systemTheme.removeEventListener("change", handleSystemChange);
  };
}

export function readStorage(key: string): string | null {
  try {
    return window.localStorage.getItem(key);
  } catch {
    return null;
  }
}

/** Returns whether the browser stored the value. */
export function writeStorage(key: string, value: string): boolean {
  try {
    window.localStorage.setItem(key, value);
    return true;
  } catch {
    return false;
  }
}

function applyTheme(preference: ThemePreference) {
  const isDark =
    preference === "dark" ||
    (preference === "system" && window.matchMedia(DARK_QUERY).matches);
  document.documentElement.dataset.theme = isDark ? "dark" : "light";
}
