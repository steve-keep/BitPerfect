import type { Metadata } from "next";
import "./globals.css";
import Navigation from "../components/Navigation";

export const metadata: Metadata = {
  title: "CDPocket - Lossless CD Ripper & Player for Android",
  description: "Rip audio CDs directly on Android via USB OTG, verify every track with AccurateRip, and play lossless FLAC over USB DACs, WiiM Wi-Fi speakers, or Android Auto.",
};

export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return (
    <html lang="en">
      <body className="antialiased bg-background text-foreground min-h-screen flex flex-col">
        <Navigation />
        <main className="flex-grow">
          {children}
        </main>
        <footer className="bg-surface py-8 text-center text-muted border-t border-surface-elevated mt-12 px-4">
          <p>Built for music lovers and audiophiles — precision CD ripping &amp; lossless playback in your pocket.</p>
          <p className="mt-2 text-sm">&copy; {new Date().getFullYear()} CDPocket</p>
        </footer>
      </body>
    </html>
  );
}
