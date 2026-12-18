# Garage Launcher (Passat CC)

1. Mets tout ce dossier sur GitHub (dossier .github inclus).
2. Onglet Actions > dernier run > Artifacts > voiture360-apk.
3. Installe app-debug.apk sur le Dudu 4.

Test des états sans CAN (adb) :
adb shell am broadcast -a com.passatcc.CAN --ez door_fl true --ez low true

Clés : door_fl door_fr door_rl door_rr trunk hood parking low high brake left right hazard
(true/false, ou 1/0). Dès que tu sais comment le Dudu 4 expose les données CAN,
il suffit de les convertir en ce broadcast.

Build local : télécharge three.min.js (r128) dans app/src/main/assets/ (car_data.js est le modèle 3D)..
