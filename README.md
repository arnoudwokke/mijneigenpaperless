# Arnouds Paperless

Eigen Android-app voor Paperless-ngx: visueel overzicht, donkere modus en uploaden zonder invullen.

## Bouwen
GitHub Actions bouwt de APK bij elke push naar `main`; download `ArnoudsPaperless-apk` bij de
laatste run onder *Actions*. Zet de ondertekensleutel als repository-secret `DEBUG_KEYSTORE_B64`
(Settings, Secrets and variables, Actions), zodat updates over de vorige versie heen kunnen.
Commit die sleutel nooit.

## Gebruik
- Vul het adres van je server in (poort 8000 is de gebruikelijke) en log in.
- Tweede adres: je Tailscale-adres (100.x). Staat Tailscale altijd aan, vul dan alleen dat adres in.
  Over gewoon http op een vreemd wifi-netwerk kan een toestel met hetzelfde thuis-IP je token ontvangen.
- Bij het toevoegen kun je optioneel een titel en labels meegeven (bij meerdere bestanden alleen labels). Delen vanuit een andere app geeft er nooit om. Delen vanuit een andere app: kies *Arnouds Paperless*.
- Scannen gebruikt de documentscanner van Google (Play-services nodig).

## Beperkingen
- Titel, afzender, soort en labels aanpassen kan per document (*Gegevens aanpassen*); nieuwe afzenders of labels maak je in de webversie. Alles is optioneel.
- Uploads gaan terwijl de app draait. Wat niet lukt blijft in de wachtrij en gaat mee zodra je de app weer opent.
- "Verstuurd" betekent dat Paperless het bestand heeft aangenomen. Faalt het verwerken daarna
  (bijvoorbeeld een dubbel document), dan zie je dat in de webversie.
- Bekijken werkt alleen met verbinding met de server.
