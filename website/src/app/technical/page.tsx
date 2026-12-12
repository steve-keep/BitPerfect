import Mermaid from "../../components/Mermaid";

export default function Technical() {
  const appArchitecture = `
graph TB
    subgraph CDPocket Android App
        APP[":app<br/>Compose UI / ViewModels / Player / USB Ripper / Wi-Fi Cast"]
        CORE[":core<br/>AccurateRip / Offset DB / SCSI Models / Metadata Services"]
    end

    APP <--> CORE
  `;

  const rippingFlow = `
flowchart TD
    A["User taps 'Rip CD'"] --> B["UsbDriveDetector + DefaultUsbTransport<br/>USB OTG permission & Bulk-Only Transport"]
    B --> C["INQUIRY + TEST UNIT READY + Capability Probe<br/>Accurate Stream, C2 & cache detection"]
    C --> D["READ TOC + Offset Lookup<br/>LBA track ranges & CD-Extra session handling"]
    D --> E["Parallel Metadata & Verification Prep<br/>AccurateRip v1/v2 + MusicBrainz + Cover Art"]
    E --> F["Per-Track Secure Extraction Loop<br/>Multi-pass read + decoy cache bust + sector overlap"]
    F --> G["Sample Offset Shift + MediaCodec FLAC Encode<br/>SAF storage + AccurateRip verify + CDPocket.jsonl"]
  `;

  const playbackPipeline = `
flowchart TD
    A["Local FLAC Library + Cached Metadata<br/>Media3 PlaybackService & PlayerRepository"] --> B{"Selected Output"}
    B -->|"USB DAC"| C["UsbAudioRenderersFactory / UsbAudioSink<br/>MIXER_BEHAVIOR_BIT_PERFECT (Android 14+)"]
    C --> D["External USB DAC<br/>44.1kHz / 16-bit PCM"]
    B -->|"WiiM / UPnP Speaker"| E["FlacHttpServer + UpnpManager<br/>Local LAN HTTP + AVTransport"]
    E --> F["WiiM / LinkPlay Streamer<br/>Direct Lossless FLAC"]
    B -->|"Phone / BT / Car"| G["AudioTrack / Bluetooth / Android Auto<br/>Artist & Album Search + Lyrics"]
  `;

  return (
    <div className="max-w-4xl mx-auto px-4 py-16">
      <div className="mb-12">
        <h1 className="text-4xl font-extrabold mb-4 border-b-4 border-primary pb-2 inline-block">
          Technical Documentation
        </h1>
        <p className="text-muted text-lg mt-4 leading-relaxed">
          Under the hood of CDPocket: pure Kotlin USB Mass Storage Bulk-Only Transport (BOT), SCSI MMC optical drive commands, AccurateRip verification, and lossless output routing.
        </p>
      </div>

      <section className="mb-16">
        <h2 className="text-3xl font-bold mb-6 text-primary">System Architecture</h2>
        <div className="bg-surface p-6 rounded-2xl text-muted leading-relaxed mb-6 space-y-3">
          <p>
            CDPocket is built in Kotlin using Jetpack Compose, Coroutines/Flow, Ktor, and AndroidX Media3 across two cleanly separated Gradle modules:
          </p>
          <ul className="list-disc pl-5 space-y-2">
            <li>
              <strong className="text-foreground">:app</strong> — Material 3 UI, foreground ripping and playback services, pure-Kotlin USB Bulk-Only Transport (<code className="text-primary">DefaultUsbTransport</code>, <code className="text-primary">UsbReadSession</code>), <code className="text-primary">MediaCodec</code> FLAC encoding, SAF file writer, USB DAC sink integration, WiiM UPnP/HTTP streaming, Android Auto browsing/search, and a Virtual CD Drive transport for hardware-free testing.
            </li>
            <li>
              <strong className="text-foreground">:core</strong> — Domain models, AccurateRip v1/v2 binary parsing and checksum verification, drive offset table lookup, SCSI MMC command specifications, output device abstractions, and metadata repositories (MusicBrainz, Cover Art Archive, iTunes, TheAudioDB, Wikipedia, and lyrics).
            </li>
          </ul>
        </div>
        <Mermaid chart={appArchitecture} />
      </section>

      <section className="mb-16">
        <h2 className="text-3xl font-bold mb-6 text-primary">USB SCSI Extraction &amp; AccurateRip Flow</h2>
        <div className="bg-surface p-6 rounded-2xl text-muted leading-relaxed mb-6 space-y-4">
          <p>
            Instead of trusting opaque media APIs, CDPocket communicates directly with USB optical drives over USB OTG using Bulk-Only Transport (CBW/CSW) and SCSI MMC-6 / SPC-4 commands:
          </p>
          <ul className="list-disc pl-5 space-y-2">
            <li>
              <strong className="text-foreground">Drive Discovery &amp; Capability Probing:</strong> Issues <code className="text-primary">INQUIRY (0x12)</code>, <code className="text-primary">TEST UNIT READY (0x00)</code>, and <code className="text-primary">SET CD SPEED (0xBB)</code> while profiling drive caching behavior, Accurate Stream support, and C2 error pointer availability.
            </li>
            <li>
              <strong className="text-foreground">TOC &amp; Session Parsing:</strong> Uses <code className="text-primary">READ TOC (0x43)</code> to map Red Book LBA sector boundaries and exclude trailing data tracks on CD-Extra / enhanced discs before computing the AccurateRip and MusicBrainz DiscIDs.
            </li>
            <li>
              <strong className="text-foreground">Cache Busting &amp; Overlap Recovery:</strong> Issues <code className="text-primary">READ CD (0xBE)</code> reads with decoy sector seeks to defeat drive hardware caching, validates overlapping sector boundaries on retries, applies sample-accurate read offset shifts, encodes directly to FLAC via <code className="text-primary">MediaCodec</code>, and logs verification results to <code className="text-primary">CDPocket.jsonl</code>.
            </li>
          </ul>
        </div>
        <Mermaid chart={rippingFlow} />
      </section>

      <section className="mb-16">
        <h2 className="text-3xl font-bold mb-6 text-primary">Playback &amp; Output Pipeline</h2>
        <div className="bg-surface p-6 rounded-2xl text-muted leading-relaxed mb-6 space-y-4">
          <p>
            CDPocket&apos;s Media3-backed <code className="text-primary">PlaybackService</code> adapts its transport to the selected output device while preserving gapless queuing, lyrics sync, and hardware volume observation:
          </p>
          <ul className="list-disc pl-5 space-y-2">
            <li>
              <strong className="text-foreground">USB DAC (Bit-Perfect):</strong> <code className="text-primary">UsbAudioRenderersFactory</code> wraps audio playback in <code className="text-primary">UsbAudioSink</code>, enabling Android 14+ <code className="text-primary">MIXER_BEHAVIOR_BIT_PERFECT</code> routing to bypass OS mixing and deliver native 44.1kHz / 16-bit PCM straight to external DAC hardware.
            </li>
            <li>
              <strong className="text-foreground">WiiM / UPnP Wi-Fi Speakers:</strong> Discovers LinkPlay and UPnP renderers via SSDP, spins up a local <code className="text-primary">FlacHttpServer</code>, and sends <code className="text-primary">AVTransport</code> playback commands so speakers pull untouched FLAC directly over your LAN.
            </li>
            <li>
              <strong className="text-foreground">Offline Cache &amp; Library Export:</strong> Artist bios and photos are matched using album-title disambiguation and cached locally (including <code className="text-primary">artist.json</code> sidecars), and your full library metadata can be exported to JSON from Settings.
            </li>
          </ul>
        </div>
        <Mermaid chart={playbackPipeline} />
      </section>
    </div>
  );
}
