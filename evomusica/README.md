<!-- SPDX-License-Identifier: AGPL-3.0-only -->
# EvoMusica

Lettore personale di musica locale per Android 10 e successivi. Il modulo si installa come app separata con identificatore `io.github.atlasdevlab.evomusica`.

## Utilizzo

- **Brani → Importa** apre il selettore di Android. Seleziona più file da Download o dalla scheda SD oppure un'intera cartella da scansionare anche nelle sottocartelle. I brani vengono letti sul posto. Se li sposti, reimportali dalla nuova posizione.
- **Seleziona → Tutti → Azioni** aggiunge più brani a una playlist o alla coda. La ricerca restringe la selezione collettiva ai risultati visibili.
- **Playlist** permette di cercare le raccolte per nome. Apri una playlist per avviarla nell'ordine salvato con **Riproduci tutto** oppure in modalità **Casuale**.
- **Player** mostra le copertine incorporate disponibili in locale. Per i brani senza copertina usa un'illustrazione a vinile. In **Effetti visivi** scegli **Vinile**, **Aurora**, **Impulso** o **Spenti**. Le animazioni decorative si fermano quando metti in pausa.
- Nel **Player** puoi ripetere il brano o la coda, attivare la modalità casuale, aggiungere ai preferiti e impostare un loop A–B. Segna A all'inizio del passaggio e B alla fine.
- **Testo** usa i tag MP3 supportati o i file `.lrc` e `.txt`. Durante l'importazione di una cartella, associa un testo con lo stesso nome del brano. Puoi importare un testo dal lettore e cercare parole anche senza digitare gli accenti. Con un LRC, puoi seguire il verso in riproduzione, toccare una riga per raggiungerla e correggere il tempo in passi di mezzo secondo. La correzione si salva per il singolo brano.
- **Sport** propone brani in base a preferiti, tempo di ascolto, salti e ascolti durante gli allenamenti. Si possono salvare i consigli in una playlist o avviare subito una sessione di 30 minuti. Il timer indipendente mette in pausa alla scadenza.

Il selettore di Android 11 e versioni successive può impedire la selezione della cartella principale Download. Lì si può usare la selezione multipla dei file. [Accesso a file e cartelle in Android](https://developer.android.com/training/data-storage/shared/documents-files#grant-access-directory)

## Importazione USB dopo la scansione

`tools/send_checked_music.py` accetta una cartella con soli file MP3 nella build di debug. Il comando esegue ClamAV su una copia temporanea, verifica seriale e modello del telefono e trasferisce soltanto i file che hanno superato la scansione. EvoMusica ricontrolla SHA-256 e dimensioni, aggiunge il lotto alla libreria e restituisce una ricevuta. I brani trasferiti risiedono nella memoria privata dell'app. Il collegamento richiede il debug USB già autorizzato sul PC. [ADB](https://developer.android.com/tools/adb) · [ClamAV](https://docs.clamav.net/manual/Usage/Scanning.html)

```powershell
python -B evomusica/tools/send_checked_music.py <cartella-MP3> --serial <seriale-USB> --adb <adb.exe>
```

Il limite è di 100 MP3 e 512 MiB per cartella. Per un Redmi di modello diverso da `2209116AG` indica anche `--model`. Il codice 3 indica che il mittente attende ancora la ricevuta. Riapri EvoMusica o rilancia il comando. Lo stesso lotto resta idempotente. Con `--remember <stato.json>` in una cartella separata dai file in ingresso, il PC salta anche i file con lo stesso SHA-256 già confermati dal telefono nei lotti precedenti. Il mittente lascia i file sorgente nella cartella di arrivo.

## Audio e udito

Il lettore usa Media3 ExoPlayer e il normale percorso audio multimediale di Android. In **Audio** scegli **Naturale**, **Voce**, **Colonne sonore** o **Sport** e premi **Applica**. **Naturale** segue le impostazioni del telefono. Gli altri profili attenuano alcune frequenze tramite l'equalizzatore della sessione, dove disponibile. **Audio di Android** apre il pannello di effetti della sessione o la pagina Suono del telefono. I controlli multimediali restano disponibili in background e a schermo bloccato. [Equalizzatore Android](https://developer.android.com/reference/android/media/audiofx/Equalizer) · [Servizio di riproduzione Media3](https://developer.android.com/media/media3/session/background-playback)

Media3 gestisce contenitori come MP3, M4A, AAC ADTS, WAV, FLAC, Ogg, Matroska e WebM. I codec disponibili vanno verificati sulla combinazione file e telefono. L'importazione può riconoscere file per i quali il dispositivo non ha un decoder utilizzabile.

In **Audio**, l'interruttore **Protezione udito** è indipendente dal profilo ed è attivo al primo avvio. Spegnendolo durante l'ascolto, il lettore mette in pausa prima di rimuovere il suo limite. Alla ripresa, il volume segue l'impostazione di Android.

Con la protezione attiva, il guadagno interno del lettore è limitato al 50%. EvoMusica legge il tipo di uscita e gli indici minimo, corrente e massimo del volume multimediale. Il limite base è a metà dei livelli disponibili con l'altoparlante e al 40% con jack, Bluetooth, audio USB o uscita generica. Se Android fornisce una curva valida, il lettore cerca un indice almeno 12 dB sotto il massimo di quell'uscita e adotta l'indice più basso tra questo e il limite base. Il pannello mostra uscita, volume, limite e attenuazione relativa quando disponibile. Con volume fisso o non regolabile continua a valere il limite del guadagno interno. [Instradamento Android](https://developer.android.com/reference/android/media/AudioRouting#getRoutedDevice()) · [Curva di volume Android](https://developer.android.com/reference/android/media/AudioManager#getStreamVolumeDb(int,int,int))

Il contatore somma i minuti riprodotti dall'app negli ultimi sette giorni. Il livello all'orecchio dipende anche da cuffie, amplificatori ed effetti applicati a valle. La pressione acustica e la dose richiedono un percorso calibrato. Il riferimento settimanale OMS/ITU per gli adulti è 80 dBA per 40 ore. [Standard OMS–ITU](https://www.who.int/publications/i/item/9789241515276) · [Dosimetria di sistema Android](https://source.android.com/docs/core/audio/sound-dose)

Il Redmi Note 9 è stato distribuito con Android 10 e MIUI. Se MIUI interrompe l'ascolto a schermo bloccato, apri le impostazioni batteria di EvoMusica e cerca **Nessuna restrizione**, se presente nella tua versione. [Specifiche Redmi Note 9](https://www.mi.com/in/redmi-note-9/specs/) · [Profili batteria Xiaomi](https://www.mi.com/my/support/article/KA-61830/)

## Build e dati

Dal repository, con JDK 17+ e Android SDK 35:

```powershell
.\gradlew.bat --configure-on-demand :evomusica:assembleDebug :evomusica:testDebugUnitTest :evomusica:lintDebug
```

Il file installabile è `evomusica/build/outputs/apk/debug/evomusica-debug.apk` ed è firmato con una chiave di debug. Il modulo non richiede EvoCore né un modello AI. Libreria, playlist, testi, coda e storico restano nei dati locali dell'applicazione. I file audio originali restano nelle cartelle scelte con il selettore.

Il codice originale segue la [licenza del repository](../LICENSE). AndroidX Media3 è distribuito con [Apache-2.0](https://github.com/androidx/media/blob/1.8.0/LICENSE).
