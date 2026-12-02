# BitPerfect

Grab a USB CD drive, plug it into your phone, and rip your CDs directly to your Android device—no laptop or desktop computer required.

[More Info](https://steve-keep.github.io/BitPerfect/)

## What BitPerfect Does

**BitPerfect** is a bit-accurate audio CD ripper and lossless music player for Android. Connect a standard USB CD/DVD drive via USB OTG, insert a disc, and extract verified, tagged **FLAC** files straight to your phone's storage.

Once ripped, you can browse your local library, view lyrics and artist info, track listening stats, and play your music directly on your phone or route bit-perfect audio to external hardware.

## Features

* **Direct Phone-to-CD Ripping**: Plug in a USB CD/DVD drive over USB OTG and rip audio CDs directly on Android without needing a computer.
* **AccurateRip Verification**: Verifies ripped tracks against the AccurateRip database (v1 and v2) to confirm your rip is bit-identical to verified reference rips.
* **Drive Offsets & Calibration**: Automatically fetches known drive read offsets from the AccurateRip database. If your drive isn't recognized, BitPerfect prompts you to either enter the offset manually or run the built-in 3-disc **Calibration Wizard**.
* **Drive Capability Detection & Cache Busting**: Detects whether your drive supports *Accurate Stream*, *C2 Error Pointers*, and audio caching, and performs decoy reads to flush drive caches during multi-pass secure extraction.
* **Lossless FLAC Encoding**: Encodes ripped audio directly to lossless FLAC using Android's native `MediaCodec` and writes files wherever you choose via Android's Storage Access Framework (internal storage or SD card).
* **Automatic Metadata, Cover Art & Lyrics**: Fetches disc tags, album artwork, artist bios, and lyrics from MusicBrainz, Cover Art Archive, iTunes/AudioDB, and lyrics services so your library is cleanly tagged from the start.
* **Built-In Player & Output Plugins**: Browse and play your ripped library on-device, with dedicated output plugins for **USB DACs** and **WiiM** network streamers.
* **Virtual CD Drive Mode**: Includes a virtual CD drive option in Settings so you can test ripping, verification, and metadata flows without physical drive hardware.

## How to Use

1. **Install BitPerfect** on your Android phone or tablet.
2. **Connect a USB CD/DVD drive** using a USB-C / USB OTG cable or adapter, and grant USB device permission when prompted.
3. **Configure your drive offset** if prompted (automatic for recognized drives, or enter manually / calibrate using the wizard).
4. **Insert an audio CD**—BitPerfect reads the Table of Contents (TOC) and automatically fetches album metadata and cover art.
5. **Choose a destination folder** and tap **Rip** to extract lossless FLAC tracks and verify them with AccurateRip.

## Architecture & Tech Stack

For contributors exploring the codebase (`Kotlin`, `Jetpack Compose`, `Coroutines`, `Ktor`):

* **`:app`** — Material 3 Jetpack Compose UI, music library, player, calibration wizard, and Settings.
* **`:core`** — USB Mass Storage / SCSI MMC command layer (`INQUIRY`, `TEST UNIT READY`, `READ TOC`, `READ CD`), sector overlap verification, AccurateRip v1/v2 verification, drive offset management, and metadata repositories.
* **`:plugin-usb-dac`** — Direct USB Audio Class (UAC) output plugin for external USB DACs.
* **`:plugin-wiim`** — Output plugin for WiiM streaming devices.

## Contributing

Found a bug or want to improve support for an optical drive or output device? Open an issue or submit a pull request.
