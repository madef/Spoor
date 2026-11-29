# Spoor

Compteur GPS vélo pour téléphone Android (Fairphone, Pixel…), en Kotlin natif, avec capteurs Bluetooth LE.

> **Version de test.** Pas encore d'enregistrement de sortie ni de navigation.

## Ce que fait cette version

- **Écran de sortie** noir et orange (pensé pour l'OLED), une seule page : tuiles selon les capteurs enregistrés (puissance 3 s, vitesse, cadence, cardio avec leur moyenne, D+, heure, durée, distance), bandeau radar vertical à droite, zone carte à la demande (vide pour l'instant).
- **GPS** à 1 Hz par la puce GNSS (LocationManager, sans services Google) : vitesse, distance, temps en mouvement, dénivelé positif.
- **Mise à jour automatique** : au lancement, Spoor compare son numéro de build à la release « test » de GitHub et propose d'installer la nouvelle version.
- **Diagnostic** : l'ancien écran de test (journal, valeurs brutes).

- **Capteurs** : recherche Bluetooth LE, ajout et retrait de capteurs. Profils lus : puissance (0x1818, puissance et cadence, ex. Favero Assioma), cardio (0x180D), vitesse/cadence (0x1816) et radar Garmin Varia (service propriétaire, décodage à vérifier).
- **Écran de test** : valeurs instantanées et moyennes, état des capteurs, journal.
- **Gestes du capteur de proximité**, traités par un service au premier plan (actifs aussi écran éteint) :
  - passage simple : affiche/masque une carte factice, ou sort du mode éco ;
  - double passage : passe en mode éco (écran noir), ou en sort avec la carte ;
  - main posée : verrouille/déverrouille le tactile.
  - Les durées se règlent sur l'écran d'accueil.
- **Verrouillage du tactile** : l'écran de test ignore toutes les touches (et le retour). Déverrouillage par main posée ou appui long sur volume bas. Les gestes système (accueil, notifications) restent actifs : une appli classique ne peut pas les bloquer.
- **Réveil de l'écran** : écran éteint, un geste rallume l'écran et affiche Spoor par-dessus le verrouillage.

## Navigation (branche de travail, appli « Spoor Nav »)

Sur la branche `claude/project-thread-3lajkq`, en cours d'essai : import d'itinéraires (fichier GPX, itinéraires Strava), virages déduits de la forme du tracé, bandeau du prochain virage sur l'écran de sortie, carte du tracé à la demande, alerte hors tracé, simulation. Cette branche compile une appli distincte, **Spoor Nav** (`io.github.madef.spoor.nav`), publiée dans la release **nav** : <https://github.com/madef/spoor/releases/tag/nav>. Elle s'installe à côté de Spoor sans la remplacer.

## Installer l'APK

Chaque push sur `main` compile l'APK avec GitHub Actions et le publie dans la release **test** :
<https://github.com/madef/spoor/releases/tag/test>

1. Sur le téléphone, ouvrir ce lien et télécharger `spoor-test.apk`.
2. Ouvrir le fichier ; Android demande d'autoriser l'installation depuis le navigateur (« sources inconnues ») : accepter.
3. Lancer Spoor, accorder Bluetooth et notifications.

L'APK est signé avec une clé de test commune (`app/debug.keystore`), ce qui permet d'installer les versions suivantes par-dessus sans désinstaller. Cette clé ne doit pas servir pour une version publique.

## Compiler soi-même

```
./gradlew assembleDebug
```

Il faut le SDK Android (compileSdk 35) et Java 17. L'APK sort dans `app/build/outputs/apk/debug/`.
