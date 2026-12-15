<p align="center"><img src="web_hi_res_512.png" width="128" alt="DV Player for Android"></p>

# DV Player for Android

**Dolby Vision profilo 7 → 8.1 in tempo reale per Android** · **Real-time Dolby Vision profile 7 → 8.1 for Android**

[🇮🇹 Italiano](#italiano) · [🇬🇧 English](#english)

DV Player è un fork non ufficiale di [Just (Video) Player](https://github.com/moneytoo/Player) di Marcel Dopita.
DV Player is an unofficial fork of [Just (Video) Player](https://github.com/moneytoo/Player) by Marcel Dopita.

**[🌐 Sito / Website](https://imperatore31.github.io/JustPlayerDV/)** · **[⬇️ Scarica l'ultima versione / Download the latest version](../../releases/latest)** · **[❤️ Sostieni il progetto / Support the project](https://paypal.me/imperatore31)**

> **🆕 Novità / What's new – [ultima versione / latest version](../../releases/latest)**
> - 🇮🇹 **Voce al centro sugli altoparlanti:** con l'audio 5.1/7.1 su alcuni tablet (per esempio Samsung) i dialoghi si sentivano a sinistra. Corretto, grazie ad avikshith2609. **Compatibilità con Nuvio migliorata:** i link HLS/DASH, anche senza estensione, ora si aprono in DV Player, gli stream che richiedono intestazioni HTTP partono, e gli episodi visti fino alla fine vengono segnati come visti. **Audio più affidabile:** se il decoder audio del dispositivo si blocca, il video riparte da solo con quello dell'app. **Corretto:** i film Dolby Vision con la traccia video che ha un nome (frequente nei remux) non partivano. Ora partono. Se un video non si può leggere, adesso compare un messaggio con la causa. Streaming più tollerante con i server lenti. **Audio olografico 7.1 per cuffie.**
> - 🇬🇧 **Dialogue centred on the speakers:** with 5.1/7.1 audio on some tablets (e.g. Samsung) the dialogue was heard on the left. Fixed, thanks to avikshith2609. **Better Nuvio support:** HLS/DASH links, even without extension, now open in DV Player, streams that need HTTP headers play, and episodes watched to the end are marked as watched. **More reliable audio:** when the device audio decoder fails, the video restarts by itself with the app's one. **Fixed:** Dolby Vision movies whose video track has a name (common in remuxes) did not start. They do now. When a video can't be read, a message now tells why. More tolerant streaming with slow servers. **7.1 virtual surround for headphones.**

---

## Italiano

### Il problema
I remux dei Blu-ray UHD (per esempio i file MKV creati con MakeMKV) usano il **Dolby Vision profilo 7** (MEL o FEL). Quasi tutti i telefoni e i tablet Android con Dolby Vision supportano solo il **profilo 8.1**: con questi file danno errore oppure mostrano solo l'HDR10.

### La soluzione
DV Player converte il video **mentre lo riproduce**, senza file temporanei e senza ricodificare:
- scarta lo strato di miglioramento (EL),
- riscrive ogni RPU Dolby Vision come RPU profilo 8.1 (come `dovi_tool -m 2 convert --discard`: il MEL viene convertito senza perdite, il FEL perde lo strato di miglioramento),
- presenta il video al decoder del dispositivo come Dolby Vision 8.1.

Funziona anche con lo streaming: per esempio da **Emby / Jellyfin / Plex** in *Direct Play* (il file MKV originale, senza transcodifica) oppure da **Stremio** e **Nuvio**, e in generale da qualsiasi app che permetta di aprire i video con un lettore esterno. Il consumo di processore è trascurabile.

In più DV Player usa sempre il **decoder Dolby Vision** per i video Dolby Vision, anche quando il dispositivo dichiara capacità inferiori a quelle reali (per esempio "P8 FHD 30" su un tablet che riproduce senza problemi il 4K). Just Player 0.219 in questi casi riproduce il 4K Dolby Vision in semplice HDR10.

### Novità sperimentale: Dolby Vision → HDR10+
Sui dispositivi **senza Dolby Vision ma con HDR10+** (per esempio Samsung e Google Pixel), DV Player può riprodurre i video Dolby Vision (profilo 7 MEL/FEL e profilo 8.1) come HDR10 con **metadati dinamici HDR10+** ricavati scena per scena da quelli Dolby Vision. Il risultato è un'approssimazione: migliore dell'HDR10 statico, ma non identico al Dolby Vision. Se il file contiene già metadati HDR10+, vengono usati quelli originali.

### Novità: audio olografico 7.1 per cuffie
Con qualsiasi cuffia o auricolare (a filo, USB-C o Bluetooth) DV Player può far sentire l'audio come se arrivasse da **casse vere intorno a te**: i dialoghi dallo schermo davanti, i surround ai lati e dietro. Funziona con lo stereo e con il 5.1/7.1 decodificato dal player (AC3, E-AC3, DTS, TrueHD…) e usa un profilo misurato incorporato nell'app.
- Si attiva con **Audio olografico per cuffie**, nella sezione *Audio olografico (cuffie)* delle impostazioni. Non c'è altro da regolare.
- Nel player compare l'icona del surround: **toccala** per confrontare con l'audio originale.
- Disattiva l'audio spaziale del telefono e delle cuffie (e quello integrato, se gli auricolari lo hanno), altrimenti l'effetto viene applicato due volte.
- Senza cuffie l'audio torna normale; con uscita HDMI verso TV o amplificatore l'effetto non interviene.

### Installazione
1. Sul dispositivo Android apri la pagina **[Releases](../../releases/latest)** e scarica il file `DVPlayer-….apk`.
2. Apri il file scaricato. Se Android lo chiede, consenti l'installazione di app sconosciute.
3. Gli aggiornamenti si installano allo stesso modo, sopra la versione precedente.

DV Player si installa accanto a Just Player, senza sostituirlo.

### Uso con Emby, Jellyfin, Plex, Stremio, Nuvio e altre app
1. Nelle impostazioni dell'app (Emby, Jellyfin, Plex, Stremio, Nuvio…) scegli di riprodurre i video con un **lettore esterno**. Con Emby, Jellyfin e Plex attiva anche la riproduzione diretta (*Direct Play*), così arriva il file originale senza transcodifica.
2. Quando avvii un film, scegli **DV Player** (tocca *Sempre* per non doverlo scegliere ogni volta).

**Nuvio** (telefono e Android TV): *Impostazioni → Riproduzione → Player → Esterno*. Attiva anche *Invia i sottotitoli al player esterno* se vuoi i sottotitoli degli add-on. DV Player riceve titolo, sottotitoli, punto di ripresa e intestazioni dello stream, e alla chiusura restituisce a Nuvio il punto raggiunto: la cronologia e il "continua a guardare" restano aggiornati.

### Impostazioni
Avvia un video, tocca lo schermo e **tieni premuta** l'icona dell'ingranaggio ⚙️ in basso a destra. In fondo all'elenco:
- **Converti Dolby Vision profilo 7 in 8.1**: attiva di default sui dispositivi che supportano il profilo 8 ma non il 7. Sotto è indicato cosa supporta il dispositivo.
- **Converti Dolby Vision in HDR10+ (sperimentale)**: attiva di default sui dispositivi con HDR10+ ma senza Dolby Vision; ha la precedenza sulla conversione nel profilo 8.1.
- **Mostra il formato HDR (stile TV)**: all'avvio di un video mostra per qualche secondo, in alto a sinistra, un'etichetta semitrasparente con il formato in uso: *Dolby Vision 8* (o il profilo nativo), *Dolby Vision 8 (7MEL)* / *Dolby Vision 8 (7FEL)* (profilo 7 convertito), *HDR10+ original* (metadati HDR10+ del file), *HDR10+ converted* (ricavati dal Dolby Vision), *HDR10* o *HLG*.
- **Luminosità per l'HDR**: i video HDR (HDR10, HDR10+, HLG, Dolby Vision) partono con la luminosità a 28 su 30, gli altri con la luminosità automatica. Durante la visione puoi sempre cambiarla con il gesto. Attiva di default.
- **Audio olografico per cuffie**: vedi sopra.
- **Diagnostica Dolby Vision**: se attiva, a ogni pausa di un video Dolby Vision mostra il decoder usato, la modalità (Dolby Vision, HDR10+ o HDR10) e quanti metadati sono stati convertiti.
- **Prova FEL (sperimentale, Android 10+; per ora solo nelle versioni di prova, non ancora nella versione pubblica)**: prende un pezzo (di default 1 minuto) di un film profilo 7 FEL e crea in *Film/DV Player* il file **A** (convertito in 8.1 come durante la riproduzione, senza lo strato FEL) e il file **B** (immagine ricostruita sul chip grafico con lo strato FEL completo e ricodificata in 8.1, con i metadati Dolby Vision originali), più un file **C** facoltativo (ricodificato senza FEL, come controllo). Guardandoli si vede se il FEL fa la differenza; il report misura anche se il dispositivo sarebbe abbastanza veloce per farlo durante la visione.

### Limiti
- Solo profilo 7 a traccia singola (strato base + miglioramento + RPU nella stessa traccia, come nei remux MakeMKV). I file con lo strato di miglioramento in una traccia separata non sono supportati.
- File e flussi progressivi (MKV, MP4, TS); non HLS/DASH. I contenuti cifrati non vengono convertiti.
- Serve un dispositivo con decoder Dolby Vision profilo 8; altrimenti il video viene riprodotto in HDR10.

Provato su: Lenovo Tab P12 Pro (Snapdragon 870, Dolby Vision) e Google Pixel 8 Pro (HDR10+). **Hai provato DV Player sul tuo dispositivo? [Facci sapere com'è andata](../../issues/new?template=device_report.yml)**, anche se funziona: ci aiuta a capire su quali telefoni e TV box il Dolby Vision si attiva.

### Sostieni il progetto
DV Player è gratuito e senza pubblicità. Se ti è utile, puoi sostenerne lo sviluppo con una donazione libera su PayPal: **[paypal.me/imperatore31](https://paypal.me/imperatore31)**. Grazie!

---

## English

### The problem
UHD Blu-ray remuxes (e.g. MKV files made with MakeMKV) use **Dolby Vision profile 7** (MEL or FEL). Almost all Android phones and tablets with Dolby Vision only support **profile 8.1**: they either fail to play these files or show plain HDR10.

### The solution
DV Player converts the video **while playing it**, with no temporary files and no re-encoding:
- the enhancement layer (EL) is dropped,
- every Dolby Vision RPU is rewritten as a profile 8.1 RPU (like `dovi_tool -m 2 convert --discard`: MEL is converted losslessly, FEL loses its enhancement layer),
- the video is handed to the device decoder as Dolby Vision 8.1.

It also works when streaming, e.g. from **Emby / Jellyfin / Plex** with *Direct Play* (original MKV file, no transcoding) or from **Stremio** and **Nuvio**, and in general from any app that can open videos in an external player. CPU usage is negligible.

DV Player also always uses the **Dolby Vision decoder** for Dolby Vision videos, even when the device declares lower capabilities than it actually has (e.g. "P8 FHD 30" on a tablet that plays 4K just fine). In that case Just Player 0.219 plays 4K Dolby Vision as plain HDR10.

### New, experimental: Dolby Vision → HDR10+
On devices **without Dolby Vision but with HDR10+** (e.g. Samsung and Google Pixel), DV Player can play Dolby Vision videos (profile 7 MEL/FEL and profile 8.1) as HDR10 with **HDR10+ dynamic metadata** derived scene by scene from the Dolby Vision metadata. It is an approximation: better than static HDR10, but not identical to Dolby Vision. If the file already carries HDR10+ metadata, the original metadata is used.

### New: 7.1 virtual surround for headphones
With any headphones or earphones (wired, USB-C or Bluetooth) DV Player can make the audio sound as if it came from **real speakers around you**: the dialogue from the screen in front, the surrounds at the sides and behind. It works with stereo and with 5.1/7.1 decoded by the player (AC3, E-AC3, DTS, TrueHD…) and uses a measured profile built into the app.
- Enable **Virtual surround for headphones** in the *Headphone virtual surround* section of the settings. There is nothing else to tune.
- A surround icon appears in the player: **tap** it to compare with the original sound.
- Turn off the spatial audio of the phone and of the headphones (and the built-in one, if your earphones have it), otherwise the effect is applied twice.
- Without headphones the audio is the normal one; with HDMI output to a TV or receiver the effect stays off.

### Installation
1. On your Android device open the **[Releases](../../releases/latest)** page and download `DVPlayer-….apk`.
2. Open the downloaded file. If Android asks, allow installing unknown apps.
3. Updates are installed the same way, over the previous version.

DV Player installs next to Just Player, it does not replace it.

### Usage with Emby, Jellyfin, Plex, Stremio, Nuvio and other apps
1. In the app settings (Emby, Jellyfin, Plex, Stremio, Nuvio…) choose to play videos with an **external player**. With Emby, Jellyfin and Plex also enable *Direct Play*, so the original file is streamed without transcoding.
2. When you start a movie, pick **DV Player** (tap *Always* so you don't have to pick it every time).

**Nuvio** (phone and Android TV): *Settings → Playback → Player → External*. Also enable *Forward subtitles to external player* if you want the add-on subtitles. DV Player receives the title, subtitles, resume point and stream headers, and when it closes it hands the reached position back to Nuvio, so history and "continue watching" stay up to date.

### Settings
Start a video, tap the screen and **long press** the ⚙️ gear icon at the bottom right. At the end of the list:
- **Convert Dolby Vision profile 7 to 8.1**: enabled by default on devices that support profile 8 but not profile 7. The device capabilities are shown below it.
- **Convert Dolby Vision to HDR10+ (experimental)**: enabled by default on devices with HDR10+ but without Dolby Vision; takes precedence over the profile 8.1 conversion.
- **Show the HDR format (TV style)**: when a video starts, a semi-transparent label in the top left corner shows the format in use for a few seconds: *Dolby Vision 8* (or the native profile), *Dolby Vision 8 (7MEL)* / *Dolby Vision 8 (7FEL)* (converted profile 7), *HDR10+ original* (the file's own HDR10+ metadata), *HDR10+ converted* (derived from Dolby Vision), *HDR10* or *HLG*.
- **Brightness for HDR**: HDR videos (HDR10, HDR10+, HLG, Dolby Vision) start at brightness 28 of 30, the other videos with the automatic brightness. You can still change it with the gesture while watching. On by default.
- **Virtual surround for headphones**: see above.
- **Dolby Vision diagnostics**: when enabled, every pause of a Dolby Vision video shows the decoder in use, the mode (Dolby Vision, HDR10+ or HDR10) and how many RPUs were converted.
- **FEL test (experimental, Android 10+; for now only in test versions, not yet in the public version)**: takes a piece (1 minute by default) of a profile 7 FEL movie and creates in *Movies/DV Player* file **A** (converted to 8.1 as during playback, without the FEL layer) and file **B** (picture rebuilt on the GPU with the full FEL layer and re-encoded as 8.1, with the original Dolby Vision metadata), plus an optional file **C** (re-encoded without FEL, as a control). Watching them shows whether FEL makes a difference; the report also measures whether the device would be fast enough to do it while playing.

### Limitations
- Single-track profile 7 only (base layer + enhancement layer + RPU in one track, as in MakeMKV remuxes). Dual-track files are not supported.
- Progressive files/streams (MKV, MP4, TS); not HLS/DASH. Encrypted content is not converted.
- A device with a Dolby Vision profile 8 decoder is required; otherwise the video plays as HDR10.

Tested on: Lenovo Tab P12 Pro (Snapdragon 870, Dolby Vision) and Google Pixel 8 Pro (HDR10+). **Tried DV Player on your device? [Let us know how it went](../../issues/new?template=device_report.yml)**, even if it works: it helps us learn on which phones and TV boxes Dolby Vision kicks in.

### Support the project
DV Player is free and ad-free. If you find it useful, you can support its development with a donation of any amount on PayPal: **[paypal.me/imperatore31](https://paypal.me/imperatore31)**. Thank you!

---

## Credits & licenses

- **[Just (Video) Player](https://github.com/moneytoo/Player)** by Marcel Dopita – [Unlicense](LICENSE). DV Player is based on Just Player 0.219; see its page for the full list of player features.
- **[dovi_tool](https://github.com/quietvoid/dovi_tool)** by quietvoid – MIT License. The RPU code in `app/src/main/java/com/brouken/player/dovi/DoviRpu.java` is a Java port of parts of its `dolby_vision` crate and is tested against its reference files (`app/src/test`).
- **[hdr10plus_tool](https://github.com/quietvoid/hdr10plus_tool)** by quietvoid – MIT License. The HDR10+ code in `app/src/main/java/com/brouken/player/dovi/Hdr10PlusMetadata.java` is a Java port of parts of its `hdr10plus` crate and is tested against its reference files.
- **[AndroidX Media3](https://github.com/androidx/media)** – Apache License 2.0. FFmpeg audio decoders – LGPL.
- **MIT KEMAR HRTF measurements** by Bill Gardner and Keith Martin, MIT Media Lab, 1994 ("HRTF measurements of a KEMAR", JASA 97 (6), 1995) – free to use with attribution. The headphone virtual surround uses a processed copy (`app/src/main/assets/hrir_kemar.bin`, see [`tools/hrtf`](tools/hrtf)).
- The measured headphone profile (`app/src/main/assets/virtual_surround/`) was captured by the author of DV Player with the tools in [`tools/capture`](tools/capture).
- The fix for the dialogue heard on the left with 5.1/7.1 audio on the built-in speakers of some devices follows the cause found by [avikshith2609](https://github.com/avikshith2609) ([issue #1](../../issues/1)), author of the [NCP](https://github.com/avikshith2609/NCP-Nuvio-Companion-Player-) fork.
- The code added by DV Player is released under the Unlicense, like Just Player, except for the parts derived from dovi_tool and hdr10plus_tool (MIT).

Dolby, Dolby Vision and the double-D symbol are trademarks of Dolby Laboratories. HDR10+ is a trademark of HDR10+ Technologies, LLC. DV Player is not affiliated with or endorsed by Dolby Laboratories or by the author of Just Player.
