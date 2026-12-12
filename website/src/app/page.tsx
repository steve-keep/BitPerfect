import Image from "next/image";
import Link from "next/link";

export default function Home() {
  return (
    <div className="max-w-5xl mx-auto px-4 py-16">
      <div className="flex flex-col items-center text-center space-y-8 mb-16">
        <Image
          src="/BitPerfect/logo.png"
          alt="CDPocket Logo"
          width={180}
          height={180}
          priority
          className="rounded-3xl shadow-[0_0_36px_rgba(0,230,118,0.28)] border-4 border-surface"
        />
        <h1 className="text-4xl sm:text-5xl font-extrabold tracking-tight">
          Welcome to <span className="text-primary">CDPocket</span>
        </h1>
        <p className="text-lg sm:text-xl text-muted max-w-2xl leading-relaxed">
          A bit-accurate audio CD ripper and lossless music player for Android. Plug in a USB CD drive via OTG, verify every track with AccurateRip, and enjoy tagged FLAC anywhere—no PC required.
        </p>

        <div className="flex flex-wrap justify-center gap-4">
          <Link
            href="/technical"
            className="px-6 py-3 bg-primary text-background font-bold rounded-full hover:opacity-90 transition shadow-[0_0_18px_rgba(0,230,118,0.35)]"
          >
            Explore the Tech
          </Link>
          <Link
            href="/faq"
            className="px-6 py-3 bg-surface-elevated text-foreground font-bold rounded-full hover:bg-surface transition border border-surface-elevated"
          >
            Read the FAQ
          </Link>
        </div>
      </div>

      <div className="grid md:grid-cols-2 gap-6">
        <div className="bg-surface p-8 rounded-2xl">
          <h2 className="text-2xl font-bold mb-3 flex items-center gap-2.5">
            <span>💿</span> Direct USB OTG Ripping
          </h2>
          <p className="text-muted leading-relaxed">
            Connect an external USB CD/DVD drive straight to your Android phone or tablet. CDPocket probes drive capabilities, flushes hardware audio caches with decoy reads, and runs multi-pass sector-overlap verification.
          </p>
        </div>

        <div className="bg-surface p-8 rounded-2xl">
          <h2 className="text-2xl font-bold mb-3 flex items-center gap-2.5">
            <span>✅</span> AccurateRip Verified
          </h2>
          <p className="text-muted leading-relaxed">
            Every extracted track is checked against the global AccurateRip database (both v1 and v2 checksums), including proper audio-session handling for CD-Extra and enhanced discs.
          </p>
        </div>

        <div className="bg-surface p-8 rounded-2xl">
          <h2 className="text-2xl font-bold mb-3 flex items-center gap-2.5">
            <span>📏</span> Offset Correction &amp; Calibration
          </h2>
          <p className="text-muted leading-relaxed">
            CDPocket matches your drive against known AccurateRip read offsets automatically—or guides you through the built-in 3-disc Calibration Wizard to measure sample offsets accurately.
          </p>
        </div>

        <div className="bg-surface p-8 rounded-2xl">
          <h2 className="text-2xl font-bold mb-3 flex items-center gap-2.5">
            <span>🏷️</span> Auto Metadata, Art &amp; Lyrics
          </h2>
          <p className="text-muted leading-relaxed">
            Automatically fetches disc tags, album artwork, verified artist bios and photos cached offline, and lyrics from MusicBrainz, Cover Art Archive, iTunes, and TheAudioDB—plus one-tap JSON library export.
          </p>
        </div>

        <div className="bg-surface p-8 rounded-2xl">
          <h2 className="text-2xl font-bold mb-3 flex items-center gap-2.5">
            <span>🎧</span> USB DAC &amp; WiiM Playback
          </h2>
          <p className="text-muted leading-relaxed">
            Enjoy gapless lossless playback on your phone, route bit-perfect PCM to external USB DACs on Android 14+, stream FLAC over Wi-Fi to WiiM / UPnP speakers, or browse and search in Android Auto.
          </p>
        </div>

        <div className="bg-surface p-8 rounded-2xl">
          <h2 className="text-2xl font-bold mb-3 flex items-center gap-2.5">
            <span>🔬</span> Diagnostic Transparency
          </h2>
          <p className="text-muted leading-relaxed">
            Every session generates detailed structured verification logs saved right beside your FLAC files, and Settings includes a Virtual CD Drive mode to test ripping and metadata flows anytime.
          </p>
        </div>
      </div>

      <div className="mt-16 bg-surface-elevated p-10 rounded-3xl text-center border border-primary/20">
        <h2 className="text-3xl font-bold mb-4">Built for Precision &amp; Ownership</h2>
        <p className="text-muted max-w-2xl mx-auto mb-8 leading-relaxed">
          Learn why avoiding sample-rate conversion matters, or dive into the SCSI MMC commands, offset pipeline, and output routing that power CDPocket.
        </p>
        <div className="flex flex-wrap justify-center gap-6">
          <Link href="/philosophy" className="text-primary hover:underline font-bold text-lg">
            Read Our Philosophy →
          </Link>
          <Link href="/technical" className="text-foreground hover:text-primary hover:underline font-bold text-lg">
            View Technical Docs →
          </Link>
        </div>
      </div>
    </div>
  );
}
