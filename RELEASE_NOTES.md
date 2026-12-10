### 🇮🇹 Novità
- **Luminosità per l'HDR:** i video HDR, HDR10+, HLG e Dolby Vision partono con la luminosità a 28 su 30, gli altri con la luminosità automatica. Si può disattivare nelle impostazioni; durante la visione puoi sempre cambiarla con il gesto.
- **Link di streaming senza estensione:** se un link (per esempio da Nuvio o Stremio) restituisce una playlist HLS o DASH, DV Player se ne accorge e la riproduce invece di dare errore. Se il server invia una pagina web al posto del video (link scaduto, accesso richiesto), compare un messaggio chiaro con quello che ha inviato.
- **Nuvio e lettori esterni:** i link HLS e DASH ora si aprono in DV Player, gli stream che richiedono intestazioni HTTP (per esempio Referer) partono, e gli episodi visti fino alla fine vengono segnati come visti in Nuvio. Se apri un nuovo video mentre DV Player è ancora aperto (per esempio in picture-in-picture), titolo, sottotitoli e punto di ripresa sono quelli giusti.
- **Audio più affidabile:** se il decoder audio del dispositivo si blocca su un file (per esempio con alcuni Dolby Digital Plus), il video riparte da solo dallo stesso punto con il decoder audio dell'app, invece di fermarsi con un errore.
- **Corretto:** i film Dolby Vision con la traccia video che ha un nome (frequente nei remux) non partivano: il caricamento si interrompeva e il player tornava al tasto play. Ora partono.
- **Messaggi di errore chiari:** se un video non si può leggere compare un messaggio, con *Dettagli* sulla causa, invece di fermarsi senza spiegazioni.
- **Streaming più tollerante:** attese più lunghe per i server lenti (30 secondi invece di 8) e reindirizzamenti tra http e https seguiti.
- **Audio olografico 7.1 per cuffie:** casse virtuali intorno a te con qualsiasi cuffia, a filo o Bluetooth. Si attiva nelle impostazioni, sezione *Audio olografico (cuffie)*.
- *Retrocompatibilità del profilo 7 Dolby Vision* diventa grigia quando una conversione Dolby Vision è attiva (non serve).

### 🇬🇧 What's new
- **Brightness for HDR:** HDR, HDR10+, HLG and Dolby Vision videos start at brightness 28 of 30, the other videos with the automatic brightness. It can be turned off in the settings; you can still change it with the gesture while watching.
- **Streaming links without extension:** when a link (e.g. from Nuvio or Stremio) returns an HLS or DASH playlist, DV Player notices and plays it instead of failing. When the server sends a web page instead of the video (expired link, login needed), a clear message shows what it sent.
- **Nuvio and other apps:** HLS and DASH links now open in DV Player, streams that need HTTP headers (e.g. Referer) play, and episodes watched to the end are marked as watched in Nuvio. Opening a new video while DV Player is still open (e.g. in picture-in-picture) now uses the right title, subtitles and resume point.
- **More reliable audio:** when the device audio decoder fails on a file (e.g. with some Dolby Digital Plus tracks), the video restarts by itself from the same point with the app's audio decoder, instead of stopping with an error.
- **Fixed:** Dolby Vision movies whose video track has a name (common in remuxes) did not start: loading stopped and the player went back to the play button. They play now.
- **Clear error messages:** when a video can't be read, a message with *Details* on the cause is shown, instead of stopping without a word.
- **More tolerant streaming:** longer waits for slow servers (30 seconds instead of 8), redirects between http and https followed.
- **7.1 virtual surround for headphones:** virtual speakers around you with any wired or Bluetooth headphones. Enable it in the settings, *Headphone virtual surround* section.
- *Dolby Vision profile 7 fallback* is greyed out while a Dolby Vision conversion is on (not needed).
