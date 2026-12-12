export default function Philosophy() {
  return (
    <div className="max-w-4xl mx-auto px-4 py-16">
      <div className="text-center mb-16">
        <h1 className="text-4xl sm:text-5xl font-extrabold mb-6">Our Philosophy</h1>
        <p className="text-xl text-primary font-medium">
          Your CD collection belongs in your pocket—verified bit-for-bit, never compromised.
        </p>
      </div>

      <div className="space-y-10">
        <section className="bg-surface p-8 rounded-2xl border-l-4 border-primary">
          <h2 className="text-2xl sm:text-3xl font-bold mb-4">The Problem with Default Mobile Audio</h2>
          <p className="text-muted leading-relaxed text-lg">
            Smartphones are built to juggle ringtones, notifications, calls, and music simultaneously. By default, Android&apos;s AudioFlinger mixer combines those streams at a fixed rate—commonly resampling 44.1kHz Red Book CD audio up to 48kHz.
          </p>
          <p className="text-muted leading-relaxed text-lg mt-4">
            Mathematically altering the sample grid changes the original PCM samples. For casual background listening that rarely shows, but for a carefully archived lossless library, preserving every bit matters.
          </p>
        </section>

        <section className="bg-surface p-8 rounded-2xl border-l-4 border-primary">
          <h2 className="text-2xl sm:text-3xl font-bold mb-4">The CDPocket Bit-Perfect Path</h2>
          <p className="text-muted leading-relaxed text-lg">
            CDPocket eliminates unnecessary processing wherever hardware allows. On Android 14+ devices paired with an external USB DAC, our Media3 USB Audio sink requests direct <code className="text-primary">MIXER_BEHAVIOR_BIT_PERFECT</code> routing so native 44.1kHz/16-bit PCM flows straight to the converter without OS mixing.
          </p>
          <p className="text-muted leading-relaxed text-lg mt-4">
            At home on Wi-Fi, CDPocket acts as a local lossless HTTP source for WiiM and compatible UPnP/LinkPlay speakers, handing the original FLAC file straight to your streamer&apos;s DAC—while still keeping Bluetooth, wired headphones, and Android Auto effortless on the go.
          </p>
        </section>

        <section className="bg-surface p-8 rounded-2xl border-l-4 border-primary">
          <h2 className="text-2xl sm:text-3xl font-bold mb-4">Trust, but Verify (AccurateRip)</h2>
          <p className="text-muted leading-relaxed text-lg">
            A fast burst rip isn&apos;t proof of accuracy. Scratches, drive read offsets, and buffered audio caches can silently corrupt samples without triggering a single OS warning.
          </p>
          <p className="text-muted leading-relaxed text-lg mt-4">
            CDPocket detects your drive&apos;s capabilities, corrects hardware read offsets, flushes drive caches with decoy reads, verifies sector boundaries, and validates v1 and v2 checksums against the global AccurateRip database. When your rip matches dozens of independent reference rips worldwide, you have mathematical proof it is exact.
          </p>
        </section>

        <section className="bg-surface p-8 rounded-2xl border-l-4 border-primary">
          <h2 className="text-2xl sm:text-3xl font-bold mb-4">The &ldquo;No-Line&rdquo; Diagnostic Interface</h2>
          <p className="text-muted leading-relaxed text-lg">
            CDPocket&apos;s interface follows a calm, high-contrast diagnostic aesthetic: dark tonal surface layering instead of harsh 1px grid lines, crisp editorial typography paired with clear status metrics, and transparent rip &amp; playback logs you can inspect or export whenever you want.
          </p>
        </section>
      </div>
    </div>
  );
}
