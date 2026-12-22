"use client";

import { ComputerIcon, Moon02Icon, Sun03Icon } from "@hugeicons/core-free-icons";
import { HugeiconsIcon } from "@hugeicons/react";
import { useId, useSyncExternalStore } from "react";

import {
  readThemePreference,
  saveThemePreference,
  subscribeToTheme,
  type ThemePreference,
} from "@/lib/theme";

const options: { icon: typeof Sun03Icon; label: string; value: ThemePreference }[] = [
  { icon: Sun03Icon, label: "Light", value: "light" },
  { icon: Moon02Icon, label: "Dark", value: "dark" },
  { icon: ComputerIcon, label: "System", value: "system" },
];

const getServerPreference = (): ThemePreference => "system";

export function ThemeSwitch({ className }: { className?: string }) {
  const name = useId();
  const preference = useSyncExternalStore(subscribeToTheme, readThemePreference, getServerPreference);

  return (
    <fieldset className={`bg-default flex h-8 pointer-coarse:h-12 shrink-0 items-center rounded-full p-0.5 ${className ?? ""}`}>
      <legend className="sr-only">Theme</legend>
      {options.map((option) => (
        <label
          key={option.value}
          className="text-muted hover:text-foreground has-checked:bg-segment has-checked:text-segment-foreground has-checked:shadow-surface has-focus-visible:outline-focus relative flex size-7 pointer-coarse:size-11 cursor-pointer items-center justify-center rounded-full transition-colors has-focus-visible:outline-2 has-focus-visible:outline-offset-2"
          title={option.label}
        >
          <input
            aria-label={option.label}
            checked={preference === option.value}
            className="absolute inset-0 cursor-pointer appearance-none rounded-full outline-none"
            name={name}
            onChange={() => saveThemePreference(option.value)}
            type="radio"
            value={option.value}
          />
          <HugeiconsIcon aria-hidden className="pointer-events-none size-3.5" icon={option.icon} strokeWidth={1.5} />
        </label>
      ))}
    </fieldset>
  );
}
