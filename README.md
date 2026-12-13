# Telecomando Hisense per Android

App Android che usa il telefono come telecomando per le TV Hisense con sistema **VIDAA**.
Comunica con la TV via Wi-Fi tramite MQTT sulla porta 36669, cioè lo stesso canale dell'app ufficiale.

## Funzioni
- Accensione/spegnimento (accensione da spenta con Wake-on-LAN), muto
- Croce direzionale + OK, Indietro, Home, Menu, Esci, Info, Sottotitoli
- Volume e canali, con ripetizione se tieni premuto. Funzionano anche i **tasti volume del telefono**
- Play, pausa, stop, avanti e indietro veloce
- Avvio rapido di Netflix, YouTube e Prime Video
- Tastierino numerico
- Ricerca automatica della TV nella rete Wi-Fi
- Associazione con codice PIN (per i modelli recenti)

## Come ottenere l'APK
**Opzione A: GitHub (senza installare nulla)**
1. Crea un repository su GitHub e caricaci il contenuto di questa cartella.
2. Il workflow `.github/workflows/build.yml` compila l'app in automatico. Lo trovi nella scheda *Actions*.
3. Apri l'esecuzione conclusa e scarica l'artifact **HisenseRemote-apk**.

**Opzione B: Android Studio**
Apri la cartella con Android Studio, poi scegli *Build › Build APK(s)*.

## Installazione e primo uso
1. Copia l'APK sul telefono e aprilo. Consenti l'installazione da "origini sconosciute".
2. Il telefono e la TV devono essere sulla **stessa rete Wi-Fi**.
3. Al primo avvio si aprono le impostazioni. Premi **Cerca TV** oppure scrivi l'IP della TV
   (sulla TV: Impostazioni › Rete › Informazioni di rete).
4. Se la TV non risponde ai tasti, premi **Associa telefono** e scrivi il PIN che compare sulla TV.
5. Facoltativo: inserisci il MAC della TV e abilita sulla TV *Wake on LAN / Wake on Wireless LAN*,
   così puoi accenderla dal telefono.

## Accensione della TV
Da spenta la TV non è raggiungibile via Wi-Fi. L'app la accende in due modi:
- **Standby rapido**: se sulla TV è attiva l'accensione rapida (*Impostazioni › Sistema › Alimentazione*,
  voce tipo "Accensione rapida" / "Fast power on" / "Instant on"), la TV resta collegata alla rete e il tasto ⏻ la riaccende subito.
- **Wake-on-LAN**: attiva sulla TV *Impostazioni › Rete › Wake on LAN* e/o *Wake on Wireless Network*.
  Il MAC della TV viene rilevato da solo la prima volta che l'app si collega con la TV accesa:
  quindi accendila almeno una volta col telecomando originale mentre l'app è aperta.

Il nome e la posizione delle voci cambiano da modello a modello. Con la TV collegata via cavo
il Wake-on-LAN è più affidabile che via Wi-Fi.

## Se la TV viene trovata ma non risponde
1. Apri ⚙ › **🩺 Diagnostica**. Qui vedi cosa risponde la TV: puoi premere **Copia** e incollare il testo in una segnalazione.
2. Se compare un PIN sulla TV, scrivilo nell'app. L'app salva il token e dalla volta dopo si collega da sola.
3. Se la diagnostica dice "errore di rete/TLS" e "potrebbe richiedere il certificato client", la TV accetta
   solo app con il certificato dell'app ufficiale VIDAA. Puoi importarlo da ⚙ › **📄 Importa certificato client**:
   prima il certificato (`.pem`), poi la chiave privata (`.key`). Il certificato non è incluso nell'app,
   perché appartiene a Hisense. Il progetto open source pyvidaa spiega come ricavarlo.
4. **♻ Dimentica associazione** cancella il token salvato e fa ripartire la richiesta del PIN.

## Come funziona l'accesso
- Firmware vecchi: utente e password fissi (`hisenseservice`), più il PIN alla prima connessione.
- Firmware recenti: credenziali che cambiano col tempo. Dopo il PIN la TV rilascia un token valido 7 giorni,
  che l'app rinnova da sola per 30 giorni. Algoritmo ricavato dal progetto open source
  [pyvidaa](https://github.com/warrenrees/myhisense-tv) (licenza MIT).
- L'orologio del telefono deve essere giusto: le credenziali dipendono dall'ora.

## Limiti
- Serve una TV Hisense con **VIDAA**. Le Hisense con Android TV / Google TV e quelle con Roku usano
  altri protocolli e non sono supportate.
- Alcuni modelli recenti accettano solo connessioni con il certificato client dell'app ufficiale (vedi sopra).
