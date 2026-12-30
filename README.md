# Legacy SMP (Fabric, Minecraft 26.3, server side only)

NOTE: this code has not been compiled or run yet. Test on a spare world first.

## Build the .jar in your browser
1. Make a new GitHub repository.
2. Upload everything in this folder (Add file > Upload files).
3. The .github folder is hidden on many computers. If it did not upload, use Add file >
   Create new file, name it .github/workflows/build.yml and paste in that file's text.
4. Open the Actions tab, wait for "build", and download "legacy-smp-mod".
   If it fails, copy the red error text and send it to Claude.

## Install
1. Set up a Fabric server for Minecraft 26.3 (Java 25).
2. Put Fabric API (0.170.0+26.3) and legacy-smp-0.1.0.jar in the server's mods folder.
3. Players join with normal Minecraft 26.3.

## Commands
- /quest post   (reward in main hand, sample of wanted items in off hand; the sample stays with you)
- /quest list, /quest complete <id>, /quest cancel <id>
- /mail send <online player>   (parcel in main hand, optional courier pay in off hand)
- /mail list, take <id>, deliver <id>, drop <id>
- /chronicle    gives a book of the world's history
- /homestead    marks your base; after 14 days away its cobblestone and stone bricks weather

## Item history
Tools gain "First used by NAME" when first used to break a block, plus a line for
Dragon, Wither, Warden and Elder Guardian kills.
