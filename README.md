# Ghast Bot (Fabric, Minecraft Java 1.21.11)

Client-side mod. Press **G** (rebind in Controls > "Ghast Bot") to toggle.

When on, it:
1. looks for a ghast within 64 blocks
2. flies to it and hits it with a sword from your hotbar
3. flies over the dropped ghast tears / gunpowder to pick them up
4. sends `/ec`
5. shift-clicks all ghast tears and gunpowder into the chest, then closes it

It turns itself off if your health drops to 6 hearts, you have no sword, you can't fly,
the chest doesn't open, or the chest is full.

## Build (Windows)
1. Extract this zip fully (do not run anything from inside the zip).
2. Install **JDK 25** (Temurin from adoptium.net). Gradle needs Java 25 to run Fabric Loom.
3. Open a terminal in this folder (click the address bar, type `cmd`, press Enter) and run:
   `gradlew.bat build`
4. The mod is `build\libs\ghastbot-1.0.0.jar` (not the `-sources` one).

Mac/Linux: `./gradlew build`

## Build on GitHub
Push this folder to a GitHub repo. The workflow in `.github/workflows/build.yml` builds it
on every push. Download the jar from the run's **Artifacts** section (unzip it first).

## Install
Put these two files in your Minecraft **mods** folder (Minecraft 1.21.11 with Fabric Loader):
- `ghastbot-1.0.0.jar`
- Fabric API for 1.21.11 (https://modrinth.com/mod/fabric-api)

If you use another launcher (FastClient, Prism, etc.) use that launcher's own mods folder.
Check `logs/latest.log`: it should list `ghastbot 1.0.0` and not say "non-fabric mod".

## Requirements in game
- You must be allowed to fly (creative mode, or a server that gives you /fly)
- A sword in your hotbar
- A server where `/ec` opens your ender chest

## Tweak
All settings (range, speed, command, health cutoff...) are constants at the top of
`src/client/java/com/ghastbot/client/GhastBotClient.java`.

## Safety
Built in: turns itself off at 6 hearts, punches ghast fireballs back, hovers above drops,
turns off in lava or when flight is lost. Set `PANIC_COMMAND` (e.g. "spawn") to also run a
command when health gets low.

Do these yourself: Fire Resistance, a Totem of Undying in your offhand, Blast/Fire
Protection armor. Test on a single ghast first. Many servers ban automated farming, so
check the rules before using it.
