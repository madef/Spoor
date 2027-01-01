# Spoor

**Spoor** est un compteur GPS vélo libre et sans but lucratif pour téléphone Android (Fairphone, Pixel…). Il est écrit en Kotlin natif, lit directement les capteurs Bluetooth LE et se passe des services Google. L'écran de sortie est orange sur noir pur, pensé pour l'OLED et les longues sorties (80 km et plus, 5 h et plus, par temps froid).

*Spoor* signifie « trace, piste » en néerlandais (prononcé « spôr »).

🇬🇧 [Read in English](README.md)

> **Version de test.** Spoor est développé et essayé par un seul cycliste. Il enregistre les sorties, affiche les données et dialogue avec les capteurs, mais la plupart des fonctions n'ont pas encore été validées sur le terrain. Attendez-vous à des imperfections et à des réglages qui changent d'un build à l'autre.

## Ce qui existe aujourd'hui

| Fonction | État |
|---|---|
| Gestes du capteur de proximité (passage simple, main posée), verrouillage du tactile | Testé sur téléphone (mode pluie depuis le menu : pas encore testé) |
| Écran de sortie, GPS, enregistrement GPX, champs configurables | Fait, premier essai dehors à venir |
| Pause automatique, relevé batterie, vent et température, puissance estimée, baromètre | Fait, pas encore validé |
| Connexion Komoot (liste des tours prévus, import en itinéraire), API non officielle | Fait, pas encore validé |
| Connexion Strava (vélos, poids, envoi automatique au-delà de 10 m parcourus, distance et temps minimum réglables) | Fait, pas encore validé |
| Radar Garmin Varia | Fait (flux V1 décodé d'après les notes libres bike-radar-docs) ; pas encore validé sur la route |
| Lumière du Varia | Seulement sur les modèles qui l'exposent en Bluetooth (RearVue 820 d'après bike-radar-docs). Le RTL515 ne le fait pas (vérifié le 30/11/2026 : services 1800, 1801, 180a, 180f, 6a4e3200 seulement) : sa lumière n'est pilotable qu'en ANT+, le menu et les réglages lumière restent donc masqués |
| Écran « Sorties » (liste, totaux, détail, sans carte) | Fait, pas encore validé |
| Activités Strava et tours réalisés Komoot dans la liste des sorties, sans doublon | Fait, pas encore validé |
| Autres sports (course à pied, marche, randonnée, natation…) repris de Strava et Komoot, filtre par sport, icône du sport sur chaque sortie | Fait, pas essayé sur un téléphone |
| Porte d'entrée en lecture seule pour l'assistant vocal Serge (sorties, analyse, profil) | Fait, pas essayé sur un téléphone |
| Itinéraires : liste unique (téléphone, tours prévus Komoot, itinéraires Strava, sans doublon), filtres source et favoris, recherche et distance, tri au choix (date de création, nom, distance, dénivelé, durée ; favoris en tête) ; détail enrichi (D−, altitudes, pente max, montées, boucle, revêtement Komoot ou OpenStreetMap) | Fait, pas encore validé |
| Atelier GPX (tuile de l’accueil, lien sous Mes itinéraires, partage de GPX vers Spoor, bouton dans un itinéraire ou une sortie) : charger des fichiers GPX, des itinéraires ou des sorties sans les ajouter à la collection ; fusionner (dans l’ordre des heures pour des sorties, trous reliés en ligne droite), découper (coupes sur le profil ou la carte), comparer deux tracés (même carte, chiffres, tracé commun à 50 m près, portions qui s’écartent, profils superposés) ; résultat téléchargé en GPX ou enregistré dans les itinéraires ou les sorties (tracé horodaté seulement, envoi Strava en option) | Fait, pas encore validé |
| Sorties : recherche et filtre de distance | Fait, pas encore validé |
| Sorties : barres par semaine, mois ou année (appui = choix de la période, ‹ › = une barre de plus ou de moins en changeant d’année au bout, appui sur l’année = choix d’une année), liste filtrée sur la période | Fait, pas encore validé |
| Analyse d’une sortie en 5 grosses icônes : Général (faits marquants, vitesse, arrêts), Puissance (normalisée, intensité, charge, kJ, meilleurs efforts vs année, 7 zones, cadence), Cœur (5 zones, dérive), Relief (montées détectées, VAM), Météo ; curseur partagé avec la carte | Fait, pas encore validé |
| Profil sportif : FTP et FC max définies (avec historique) et toujours estimées sur toutes les sorties, courbe d’évolution ; lecture en tâche de fond de la puissance et du cardio des activités Strava (50 par quart d’heure, 850 par jour, Wi-Fi seul en option) | Fait, pas encore validé |
| Météo d’une sortie (Open-Meteo : observée, aussi pour les anciennes sorties ; prévision relevée au départ) : vent face/côté/dos sur la carte, température, ressenti, rafales, pluie, coût du vent estimé | Fait, pas encore validé |
| Navigation étape par étape et cartes hors ligne | En cours sur une branche séparée (voir plus bas) |

### Revêtement des itinéraires

Dans le détail ou le plein écran d’un itinéraire, le choix **Pente / Revêtement** colore le tracé. La légende donne, pour chaque catégorie, sa couleur, sa distance et sa part du parcours ; le point touché indique aussi son revêtement. **Komoot est prioritaire** lorsque ses tronçons sont disponibles et n’est jamais écrasé par une réponse OpenStreetMap tardive. Pour un GPX ou un itinéraire Strava sans revêtement Komoot, Spoor interroge **Overpass par sections d’environ 5 km**, séquentiellement, avec un chevauchement d’au moins un point et une marge géographique de 40 m aux jonctions. Après **chaque section réussie**, les valeurs connues sont sauvegardées sur le téléphone, le tracé et la légende sont mis à jour, et un texte **« Revêtement : section X/Y »** accompagné d’une barre de progression indique l’avancement. Les petites sections restent donc rapides et un long trajet avance réellement à l’écran au lieu d’attendre une réponse globale.

Les requêtes ciblent toujours des cercles de **40 m autour de points espacés de 75 m maximum**, avec le filtre `highway` : ni le nom, ni le contenu du GPX ne sont transmis. Les virages significatifs sont conservés par une simplification à 2 m et les longs intervalles sont interpolés. Spoor groupe au plus 100 points par requête et espace les appels de **400 ms**, y compris entre deux sections. La limite de **40 requêtes** et celle de **250 km** s’appliquent désormais **par section/appel**, pas à tout le trajet ; une protection contre les entrées absurdes refuse les chargements de plus de **2 000 km**. Cela borne le travail sans garantir qu’Overpass ne sera jamais saturé.

Le mode Revêtement est utilisable avec des données **partielles** : les parties déjà chargées sont colorées, tandis que les parties en attente ont un gris distinct et la mention **« Pas encore chargé »**. Ce gris ne signifie pas **Inconnu** : UNKNOWN est réservé à une réponse OSM réellement chargée sans revêtement renseigné, et Spoor ne déduit toujours pas d’asphalte du seul tag `highway`. En cas d’échec ou de saturation, le chargement s’arrête sans effacer les sections précédentes ; un message court, la progression conservée et un bouton **« Continuer le revêtement »** (ou **« Réessayer le revêtement »** sans donnée) permettent une reprise manuelle des seules sections manquantes. À la réouverture, une reprise automatique est tentée une fois, sans retélécharger les sections présentes. Quand toutes les sections sont chargées, l’état **complet** est enregistré pour ne plus relancer automatiquement ; un état **partiel** reste distinct. Les aperçus avant import affichent aussi la progression et les valeurs partielles : l’import n’est pas bloqué et sauvegarde ce qui est présent, avec possibilité de continuer ensuite dans le détail de l’itinéraire. Les données OpenStreetMap sont créditées à leurs contributeurs.

### Écran de sortie

- Une seule page, orange sur noir. Chaque donnée est une tuile de même taille ; vous choisissez lesquelles s'affichent et dans quel ordre (**Champs de l'écran**). Chaque champ peut être *toujours affiché*, *affiché si le capteur émet* ou *masqué*.
- Champs : puissance (3 s et moyenne), vitesse (et moyenne), cadence (et moyenne), cardio (et moyenne), dénivelé positif, temps en mouvement (et durée totale), distance, heure, vent (sens par rapport à vous, réel et ressenti), température extérieure.
- Barre d'état : précision GPS ou satellites, pause, capteurs, radar, vélo. Chaque capteur affiche son état en clair : **OK** (il envoie des mesures, point plein), **…** (connecté mais muet, par exemple pédalier à l'arrêt), **OFF** (pas connecté : éteint, endormi ou hors de portée ; cercle vide, texte pâle).
- Bandeau radar vertical à droite quand un Varia est enregistré (toi en haut, les véhicules arrivent du bas, à 150 m, une petite voiture vue de dessus par véhicule) : vert 3 s quand la route redevient libre, orange quand un véhicule approche, rouge quand il arrive plus vite que le seuil (30 km/h par défaut). Contour en pointillés si le radar est perdu.
- Une zone carte s'affiche à la demande. Elle est vide dans cette version (« carte : bientôt »).
- **Retour au premier plan** : si une autre appli recouvre l'écran de sortie pendant une sortie, Spoor revient au bout de 30 s (réglable, 0 = jamais), seulement écran allumé et déverrouillé, hors appel, et si aucun autre écran de Spoor n'est ouvert. Il faut autoriser « Afficher par-dessus les autres applis » (Réglages → Autorisations).
- **Mode éco** : écran entièrement noir, puis Android éteint l'écran. Après un réveil, Spoor repasse en éco au bout de 10 s (réglable, 0 = jamais).

### Commandes sans toucher l'écran

Le capteur de proximité (en haut de l'écran) est lu par un service au premier plan, y compris écran éteint :

| Geste | Écran de sortie | En éco ou écran éteint |
|---|---|---|
| Passage simple de la main | Affiche ou masque la zone carte | Réveil |
| Double passage | Mode éco | Réveil avec la zone carte |
| Main posée (≥ 1,2 s) | Menu de la sortie | Menu de la sortie |

- Le téléphone vibre à chaque geste. Les durées se règlent dans **Réglages**. Lors du premier essai, le double passage apparaissait dans le journal sans effet perceptible ; son réglage peut encore changer.
- **Proximité coupée** : la tuile **Proximité** du menu complet (au toucher) coupe les gestes du capteur de proximité tant que le tactile est actif ; le choix est gardé d'une sortie à l'autre. En mode pluie, les gestes reviennent d'eux-mêmes (c'est alors la seule commande avec les boutons volume).
- **Mode pluie** : le tactile est actif par défaut ; **deux tapes** sur l'écran ouvrent le menu rapide. Sous la pluie, l'entrée **Mode pluie** (icône pluie) du menu rapide ou du menu complet bloque le tactile pour que les gouttes ne déclenchent rien ; **Débloquer le tactile** dans le menu rapide (main posée sur le capteur, ou double appui / appui long sur un bouton volume) y met fin. Les gestes système (accueil, notifications) restent actifs : une appli classique ne peut pas les bloquer.
- **Appui long sur volume bas**, ou **double appui sur un bouton volume** (en moins de 0,4 s, aussi en mode pluie) : ouvre le menu rapide de la sortie. Un appui simple zoome toujours la carte ; sur un double appui, le premier zoom est annulé. Pas encore testé sur téléphone.
- Écran éteint, un geste rallume l'écran et affiche Spoor par-dessus le verrouillage (sur Android 14 et plus, autoriser les « notifications plein écran » dans **Réglages → Autorisations Android**).

### Capteurs (Bluetooth LE uniquement, pas d'ANT+)

- Écran **Capteurs** : recherche, ajout, retrait. Profils standard : puissance (0x1818 : puissance et cadence, ex. Favero Assioma), cardio (0x180D), vitesse et cadence (0x1816).
- Radar Garmin Varia par son service propriétaire. Spoor demande d'abord l'appairage Bluetooth, que le radar exige. Bip sur le son des alarmes (entendu même téléphone en silencieux) à l'arrivée d'un véhicule, double bip s'il arrive vite, vibration au choix, et réveil de l'écran (éco ou éteint) pour un véhicule rapide. La lumière arrière se commande depuis le menu rapide (marche/arrêt, modes fixe et peloton ; clignotants seulement si activés dans les réglages) et est éteinte au départ de chaque sortie par défaut.
- Un capteur absent au départ (éteint, endormi) est cherché pendant toute la sortie par une recherche Bluetooth filtrée sur son adresse : dès qu'il émet, Spoor s'y connecte et l'enregistre. Pas encore testé sur la route.
- Sans capteur de puissance, Spoor affiche une **puissance estimée** à partir de la vitesse, de la pente, du vent, de la température, de l'altitude et du poids du cycliste et du vélo. C'est une estimation (±15 à 25 %).
- Le baromètre du téléphone, s'il existe, donne une altitude plus stable pour la pente et le dénivelé.

### Vélos et cycliste

- **Vélos et cycliste** : poids du cycliste équipé et liste des vélos (nom, type route / gravel / VTT / ville, poids, capteurs montés dessus).
- Spoor prend le premier vélo dont un capteur émet ; pendant une sortie, ce vélo est gardé jusqu'à la fin même si le capteur s'endort (un capteur allumé en route fait donc passer la sortie sur son vélo). Sinon le vélo par défaut, choisi dans l’écran Vélos (à défaut, le premier vélo sans capteur associé). Le type règle l’aérodynamisme et le roulement pour la puissance estimée.
- La taille des pneus (choisie dans une liste) n'apparaît que si vous avez un capteur de vitesse.

### Enregistrement

- GPS à 1 Hz par la puce GNSS (`LocationManager`, sans services Google) : vitesse, distance, temps en mouvement, dénivelé positif (compté seulement en roulant).
- **Pause automatique** sous 3 km/h pendant 5 s (désactivable) : moyennes et temps en mouvement hors pauses.
- À la fin de la sortie, la trace est enregistrée en **GPX** dans `Téléchargements/Spoor/spoor-AAAA-MM-JJ-HHMM.gpx`, un point par seconde, avec puissance, cardio et cadence dans les extensions lues par Strava et Komoot.
- Un **relevé batterie** est enregistré à côté (`…-batterie.csv`, une ligne toutes les 30 s : pourcentage, courant, tension, température, état de l'écran et du GPS), avec un résumé sur l'accueil (% par heure, autonomie estimée).
- **Mes sorties** (accueil) : totaux de la semaine, du mois ou de l'année (distance, temps en mouvement, dénivelé), liste des sorties et détail de chacune (moyennes et maxima de puissance, cardio, cadence, vitesse max), avec envoi à Strava, partage du GPX, **Modifier la sortie** (nom, type de sortie et vélo ; case pour mettre aussi à jour l'activité Strava : nom, type de sport, et vélo s'il a été importé de Strava). Nom automatique : « Sortie » + désignation du vélo si elle est remplie (« Sortie vélo trekking »), sinon type et moment (« Sortie gravel du matin ») et suppression de la liste (la copie dans Téléchargements est gardée). Chaque sortie est aussi gardée dans l'appli ; les GPX de `Téléchargements/Spoor` créés depuis l'installation sont repris. Les activités Strava et les tours réalisés Komoot de tous les sports figurent dans la même liste, avec leur source et l'icône de leur sport en bas de la vignette (vélo, coureur, marcheur…) ; une rangée de boutons au-dessus du graphique filtre le graphique, les totaux et la liste par sport (elle n'apparaît que s'il y a plus d'un sport). La première synchronisation après ce changement relit tout l'historique Strava et Komoot pour y ajouter les autres sports. À pied, la liste donne l'allure au lieu de la vitesse. La puissance estimée et le profil sportif (FTP, FC max, records de puissance) ne se nourrissent que des sorties à vélo ; une sortie présente à plusieurs endroits (départ à 15 min près, distance à 10 % près) n'apparaît qu'une fois. La liste des sorties distantes est gardée sur le téléphone et seules les plus récentes sont demandées ; le tracé complet est téléchargé à l'ouverture. La liste s'affiche par 30. Lire les activités Strava demande l'autorisation `activity:read_all` : une connexion d'avant le build 44 doit être refaite.

### Météo

Le vent et la température viennent d'[Open-Meteo](https://open-meteo.com/) (gratuit, sans clé), rafraîchis toutes les 10 minutes à partir de la position arrondie à environ 1 km. Il faut du réseau, et ils ne sont demandés que si le champ vent ou température est affiché. Le capteur de température du téléphone est utilisé à la place s'il en a un (rare).

**Météo du parcours** (bouton dans l'aperçu d'un itinéraire, Komoot, Strava ou importé) : à partir d'une heure de départ et d'une vitesse moyenne (durée Komoot si connue, sinon réglable, plus lente en montée), Spoor estime l'heure de passage à chaque point et lit la prévision horaire Open-Meteo à cet endroit (une requête, points tous les ~5 km, 7 jours). Carte du vent (tracé rouge de face, beige de côté, vert dans le dos, pluie surlignée en violet), note sur 10 de chaque heure de départ de la journée avec la meilleure en vert, trois points à retenir, et profil météo (altitude, vent relatif, pluie, température et ressenti à vélo). Pas encore testé sur téléphone.

### Strava

Facultatif. Spoor peut importer vos vélos et votre poids, et envoyer chaque sortie automatiquement. Chaque utilisateur crée sa propre application API Strava ; l'identifiant et le secret restent sur le téléphone et ne sont jamais dans ce dépôt.

1. Sur strava.com, ouvrir **Paramètres → Mon application API** (<https://www.strava.com/settings/api>).
2. Remplir : nom `Spoor`, catégorie `Training`, site `https://github.com/madef/Spoor`, et **Domaine du rappel d'autorisation** : `localhost`.
3. Dans Spoor, ouvrir **Strava**, coller l'**ID client** et le **Secret client**, puis **Se connecter à Strava** et accepter dans le navigateur.
4. Spoor importe alors vos vélos et votre poids. L'option **Envoyer automatiquement chaque sortie à Strava** est cochée par défaut.

L'envoi transmet le fichier GPX en fin de sortie. Strava le traite ensuite de son côté pendant quelques minutes.

## Installer

Chaque push sur `main` compile l'APK avec GitHub Actions et le publie dans la release **test** :
<https://github.com/madef/spoor/releases/tag/test>

1. Sur le téléphone, ouvrir ce lien et télécharger `spoor-test.apk`.
2. Ouvrir le fichier. Android demande d'autoriser l'installation depuis le navigateur (« sources inconnues ») : accepter.
3. Lancer Spoor et accorder Bluetooth, localisation et notifications.

Prérequis : Android 12 ou plus récent (minSdk 31), Bluetooth LE. GPS, capteur de proximité et baromètre sont utilisés s'ils existent.

**Mises à jour** : au lancement (jamais pendant une sortie), Spoor lit le numéro de build publié dans la release test (`version.txt`) et propose d'installer la nouvelle version. On peut aussi vérifier depuis **Mise à jour** sur l'accueil. Tous les builds de test sont signés avec une clé de test commune (`app/debug.keystore`) : une nouvelle version s'installe par-dessus la précédente sans désinstaller. Cette clé ne doit jamais servir pour une version publique.

**Diagnostic** : valeurs brutes des capteurs, journal des gestes, et bouton **Tester le réseau** qui vérifie l'accès DNS et HTTP à GitHub et Open-Meteo.

L'interface de l'appli est en français pour l'instant.

## Navigation (en cours, appli séparée)

La navigation étape par étape est développée sur la branche `claude/project-thread-3lajkq` et **ne fait pas encore partie de l'appli principale**. Cette branche compile une appli distincte, **Spoor Nav** (`io.github.madef.spoor.nav`), publiée dans la préversion **nav** : <https://github.com/madef/spoor/releases/tag/nav>. Elle s'installe à côté de Spoor sans la remplacer.

Ce qu'elle essaie :

- Import d'itinéraires depuis un fichier GPX, depuis vos itinéraires Strava ou vos tours prévus Komoot (dans les deux cas : liste avec vignettes, détail avant import : carte hors ligne, profil d'altitude, revêtement). Komoot n'a pas d'API publique : Spoor utilise l'API interne des applis Komoot (même méthode que KomootGPX), que Komoot peut changer ou bloquer à tout moment. Le mot de passe sert une fois et n'est pas gardé ; le jeton renvoyé est chiffré par le Keystore Android.
- Virages déduits de la forme du tracé (changement de direction de plus de 35°, sans noms de rue), alerte 150 m avant chaque virage, alerte hors tracé, sens inverse.
- Cartes hors ligne téléchargées par région ou pays (Mapsforge, données OpenStreetMap de download.mapsforge.org), en couleur sur fond noir : forêts, prairies, eau, points d'eau et sources, pistes et sentiers distincts.
- Pentes : le tracé suivi change de couleur selon la pente (orange sous 4 %, puis de plus en plus rouge à 8 % et 12 %). Sans itinéraire, les routes autour de soi montrent aussi leurs pentes, grâce au relief (SRTM, environ 3 Mo par dalle de 1°) à télécharger depuis **Cartes hors ligne**.
- Carte automatique : elle s'affiche 200 m avant un virage et dans les montées de plus de 3 % (réglable dans **Réglages**) ; un passage de main la garde, un autre la range. Les boutons volume zooment quand la carte est visible.
- Menu rapide sans toucher l'écran : main posée = ouvrir puis valider le bouton entouré, passage = suivant, double passage = fermer (volume bas : suivant, volume haut : précédent, appui long sur l'un ou l'autre : valider). Il sert à passer en mode pluie ou en éco, réactiver le tactile, choisir un itinéraire (avec aperçu du tracé, du plus proche au plus loin), terminer la sortie ou ouvrir le menu complet en tuiles.
- Profils d'écran (à la place de « Champs de l'écran ») : tuiles, ordre et visibilité par profil, et quatre modes pour la puissance (masquée ; toujours, estimée sans capteur ; toujours, capteur seulement ; seulement si le capteur émet).
- Une simulation (un cycliste virtuel à 25 km/h) pour vérifier les annonces ; les sorties simulées ne sont pas envoyées à Strava.

Rien de cela n'a encore été essayé dehors, et le téléchargement des cartes n'a pas pu être testé depuis l'environnement de compilation.

## Compiler soi-même

```
./gradlew assembleDebug
```

Il faut le SDK Android (compileSdk 35) et Java 17. L'APK sort dans `app/build/outputs/apk/debug/`. Spoor Nav se compile sur sa branche avec `./gradlew assembleDebug -PspoorNav=true`.

L'appli principale n'a aucune dépendance tierce : l'interface est construite en code (pas de layout XML) et l'écran de sortie est dessiné sur un `Canvas`.

| Fichier | Rôle |
|---|---|
| `SpoorService.kt` | Service au premier plan : capteurs, GPS, proximité, enregistrement, pause automatique |
| `RideActivity.kt`, `RideView.kt` | Écran de sortie, gestes, verrouillage du tactile, mode éco |
| `BleSensors.kt` | Connexion et décodage Bluetooth LE (puissance, cardio, vitesse/cadence, radar) |
| `Varia.kt` | Radar Varia (véhicules, vitesse d'approche, alertes) et modes de la lumière |
| `ProximityGestures.kt` | Passage simple, double passage, main posée |
| `GpsTracker.kt`, `GpxRecorder.kt` | GPS et fichier GPX |
| `Rides.kt`, `RidesActivity.kt`, `RideDetailActivity.kt` | Écran des sorties : lecture des GPX, totaux, détail, partage |
| `PowerEstimator.kt`, `Bikes.kt` | Puissance estimée, vélos |
| `Wind.kt` | Vent et température Open-Meteo |
| `RouteWeather.kt`, `WeatherActivity.kt` | Météo prévue le long d'un itinéraire |
| `Sport.kt` | Sport d'une sortie (vélo, course, marche…), d'après les types de Strava et Komoot |
| `SportProvider.kt` | Fournisseur de contenu en lecture seule pour une autre appli du téléphone (Serge) : sorties, analyse, profil ; l'appelant est reconnu par son certificat de signature |
| `Strava.kt` | OAuth Strava, vélos, envoi |
| `Komoot.kt`, `KomootActivity.kt` | Komoot (API non officielle) : connexion, tours prévus, import |
| `BatteryLogger.kt` | Relevé batterie |
| `Updater.kt` | Mise à jour automatique depuis la release test |

## Licence

Spoor est un logiciel libre, publié sous la [licence publique générale GNU v3.0](LICENSE) (GPL-3.0). Vous pouvez l'utiliser, l'étudier, le partager et le modifier ; les versions que vous distribuez doivent rester sous la même licence, avec leur code source.
