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

## Limiti
- Serve una TV Hisense con **VIDAA**. Le Hisense con Android TV / Google TV e quelle con Roku usano
  altri protocolli e non sono supportate.
- Alcuni firmware VIDAA molto recenti (circa dal 2023) richiedono un certificato client dell'app
  ufficiale, che questa app non ha. Su quei modelli la connessione può essere rifiutata.
