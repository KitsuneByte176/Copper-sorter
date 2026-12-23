# CopperSorter 3.2.0 - source

Plugin for Arclight (Fabric) on Minecraft 26.3. Java 21+ source, runs on Java 25.

## Layout
- src/dev/coppersorter/CopperSorterPlugin.java  - main class: commands, menus, settings, data, path stick
- src/dev/coppersorter/Room.java                - all golem logic for one sorting room
- src/dev/coppersorter/Categorizer.java         - decides what category an item belongs to
- src/dev/coppersorter/Types.java, Stats.java   - small data classes
- resources/plugin.yml, resources/config.yml

## Build it yourself
You need a JDK (21 or newer) and the Bukkit API classes that your server provides.
Arclight keeps them inside the installer jar as `common.jar`:

    unzip arclight-fabric-26_3-*.jar common.jar
    mkdir -p out
    javac --release 21 -proc:none -cp common.jar:"libraries/*" -d out $(find src -name '*.java')
    jar --create --file CopperSorter.jar -C out dev -C resources plugin.yml -C resources config.yml

`libraries/*` is the folder your Arclight server creates on first start (it holds Adventure, Guava and
other libraries that the Bukkit API classes refer to). If you compile somewhere else, point -cp at a
folder containing those jars.

## License
Copyright (C) 2026 KitsuneByte 

Licensed under AGPL-3.0-or-later. See the [LICENSE](LICENSE) file.
