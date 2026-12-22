import "./globals.css";

import { Inter, Roboto_Mono } from "next/font/google";
import type { ReactNode } from "react";

import { preferenceScript } from "@/lib/theme";

const inter = Inter({ subsets: ["latin"], variable: "--font-inter" });
const robotoMono = Roboto_Mono({ subsets: ["latin"], variable: "--font-roboto-mono" });

export const metadata = {
  title: {
    template: "%s | Store",
    default: "Store",
  },
  description: "Documentation for Store — a Kotlin Multiplatform library for reading and writing data.",
};

export default function RootLayout({ children }: { children: ReactNode }) {
  return (
    // The head script sets the theme and sidebar state before React hydrates.
    <html className={`${inter.variable} ${robotoMono.variable}`} lang="en" suppressHydrationWarning>
      <head>
        <script dangerouslySetInnerHTML={{ __html: preferenceScript }} />
      </head>
      <body className="store-docs bg-background text-foreground min-h-dvh antialiased">{children}</body>
    </html>
  );
}
