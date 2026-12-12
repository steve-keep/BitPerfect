export default function FAQ() {
  const faqs = [
    {
      question: "What hardware do I need to use CDPocket? 🔌",
      answer:
        "You need an Android phone or tablet that supports USB OTG, a standard external USB CD/DVD drive, and a USB-C / USB OTG adapter (plus external USB power if your optical drive draws more current than a phone port provides). For external listening, you can also connect a USB DAC or stream over Wi-Fi to WiiM / UPnP speakers.",
    },
    {
      question: "Why rip CDs on Android instead of a PC? 📱",
      answer:
        "CDPocket puts EAC-grade secure extraction and AccurateRip verification right in your pocket. Whether you want to rip a thrift-store or record-shop find immediately without booting up a computer, or archive discs directly to your phone's storage or SD card as tagged FLAC files, everything happens in one self-contained workflow.",
    },
    {
      question: "What makes CDPocket's ripping 'secure'? 🛡️",
      answer:
        "CDPocket never blindly trusts a single raw drive read. It probes your drive's hardware capabilities (Accurate Stream, C2 pointers, and audio caching), issues decoy reads to flush hardware caches during re-reads, verifies sector overlaps at track boundaries, and checks every track's checksum against the global AccurateRip v1 and v2 database.",
    },
    {
      question: "What are Drive Read Offsets and the Calibration Wizard? 📏",
      answer:
        "Every optical drive model reads audio samples slightly early or late relative to standard Red Book boundaries. CDPocket automatically looks up your drive's known sample offset from the AccurateRip offset database. If your drive isn't listed yet, you can enter a known offset manually or run the built-in 3-disc Calibration Wizard to measure it automatically.",
    },
    {
      question: "How does CDPocket avoid Android audio resampling? 🎛️",
      answer:
        "By default, Android's AudioFlinger mixer resamples audio streams (typically to 48kHz) to mix system sounds together. When playing to an external USB DAC on Android 14+, CDPocket enables MIXER_BEHAVIOR_BIT_PERFECT via its USB Audio sink so 44.1kHz / 16-bit PCM passes cleanly without resampling. When streaming to WiiM speakers over Wi-Fi, CDPocket serves the original FLAC file directly over local HTTP via UPnP.",
    },
    {
      question: "Which speakers and playback integrations are supported? 🔊",
      answer:
        "Play through your phone speaker or wired headphones, Bluetooth devices, external USB DACs, or WiiM / LinkPlay UPnP speakers on the same Wi-Fi network. CDPocket also supports Android Auto with full library browsing and search by both artist and album.",
    },
    {
      question: "How are metadata, artist bios, and library exports handled? 🗂️",
      answer:
        "When you insert a CD, CDPocket computes the DiscID and queries MusicBrainz, Cover Art Archive, iTunes, TheAudioDB, Wikipedia, and lyrics providers—verifying artist matches against album titles and caching bios and photos locally for offline viewing. You can also export your entire library's metadata as a single JSON file from Settings for backup or use with LLM tools.",
    },
  ];

  return (
    <div className="max-w-4xl mx-auto px-4 py-16">
      <div className="text-center mb-12">
        <h1 className="text-4xl font-extrabold mb-4">Frequently Asked Questions</h1>
        <p className="text-muted text-lg">
          Everything you need to know about ripping, verifying, and playing lossless CDs with CDPocket.
        </p>
      </div>

      <div className="space-y-6">
        {faqs.map((faq, index) => (
          <div key={index} className="bg-surface p-6 rounded-2xl border border-surface-elevated">
            <h2 className="text-xl font-bold text-primary mb-3">{faq.question}</h2>
            <p className="text-foreground leading-relaxed">{faq.answer}</p>
          </div>
        ))}
      </div>
    </div>
  );
}
