import type { Metadata } from "next";

import { StoreMark } from "@/components/brand/StoreMark";
import { StoreShapes } from "@/components/brand/StoreShapes";
import { HeroThesis } from "@/components/hero/HeroThesis";
import { KeyEngineTrace } from "@/components/hero/KeyEngineTrace";
import { HomeHeader } from "@/components/shell/HomeHeader";

export const metadata: Metadata = {
  title: "Store 6",
  description: "Build a Kotlin Multiplatform Store that coordinates network, persistence, and memory.",
};

export default function HomePage() {
  return (
    <div className="flex min-h-dvh flex-col">
      <HomeHeader />
      <main className="flex flex-1 items-center">
        <section
          aria-labelledby="hero-thesis"
          className="mx-auto grid w-full max-w-[75rem] items-center gap-12 px-4 pt-8 pb-16 sm:px-6 lg:grid-cols-[minmax(0,0.85fr)_minmax(0,1fr)] lg:gap-16"
        >
          <HeroThesis />
          <div className="relative min-w-0">
            <div aria-hidden="true" className="store-dot-grid absolute inset-x-0 -top-10 h-96 sm:-inset-x-6" />
            <div className="relative flex flex-col items-center gap-6 pb-10">
              <StoreMark className="h-32 w-auto sm:h-40" />
              <StoreShapes className="h-4 w-auto" />
            </div>
            <KeyEngineTrace />
          </div>
        </section>
      </main>
    </div>
  );
}
