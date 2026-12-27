# ModInjector

Load Fabric mods into a running Minecraft, without restarting the game.

![License](https://img.shields.io/github/license/efetutorial/ModInjector)
![Minecraft](https://img.shields.io/badge/Minecraft-26.3-brightgreen)
![Platform](https://img.shields.io/badge/platform-Linux%20%7C%20Windows-blue)

ModInjector turns an ordinary Fabric mod into a native library. Load the library into the game process, and the mod starts working in the world you are already playing. The mod itself does not need any changes.

## Features

- **Mixins on loaded classes.** Injections, overwrites, accessors, new fields, methods and interfaces, including MixinExtras.
- **Access wideners**, even for final and sealed classes.
- **New content.** Blocks, items, block entities, menus and other registry entries, with their recipes, tags and models.
- **Missed events.** Listeners of Fabric API get the game start, world join and command registration that happened before the mod was loaded. Mixins get the end of the constructor of Minecraft.
- **Complete mod format.** Entrypoints, nested jars, language adapters, mixin plugins, resources and data packs.
- **Key bindings** from Fabric API, which keep the chosen keys between sessions.
- **Short pauses.** Loading usually causes a few hitches of 50 - 120 ms, or up to about 400 ms for mods with new models. After that the game runs at its normal speed.
- **Several mods at once.** Load them one after another in the same session.
- **Safe failures.** If a mod can't be applied or its entrypoint fails, the changes are rolled back and the game continues.

## Requirements

- Minecraft 26.3 with Fabric Loader 0.20.1, running on Java 25
- To build: JDK 17 or newer, CMake 3.28 or newer, Ninja and a C++23 compiler with module support, such as GCC 16

Other versions may work, but are not supported.

## Getting started

Clone the repository and build the injector:

```bash
git clone https://github.com/efetutorial/ModInjector.git
cd ModInjector
./gradlew build
```

Pack your mod into a library:

```bash
cmake -G Ninja -S native -B build -DMOD_JAR=/path/to/mod.jar
cmake --build build
```

Load it into the game.

**Linux.** Find the process with `jcmd -l`, then run as the same user:

```bash
jcmd <pid> JVMTI.agent_load /absolute/path/to/build/libmodinjector.so
```

**Windows.** Load `modinjector.dll` into the game process with any DLL injector. Windows support is experimental.

The game log shows the progress with the `[Injector]` prefix. To load another mod, build it in a separate folder (`-B build-other`).

## Worlds with new blocks and items

Blocks and items are saved in the world like those of any other mod. Before you open such a world again, load the mod from the title screen. If you forget, the game warns about missing content: cancel and load the mod first, otherwise its blocks and items will be removed from the world.

Make a backup before you add content to a world you care about.

## Limitations

- New biomes, dimensions and enchantments appear only after the world is opened again.
- Mods that detect joining a world with their own mixins, such as LambDynamicLights, must be loaded from the title screen. In an open world they may crash the game.
- Mods that extend loaded enums or change static data created at startup, such as FerriteCore, are not compatible.
- An open world has limited space for new block states. Very large mods should be loaded from the title screen.
- Mods can't be unloaded. Restart the game to remove them.

## How it works

The JVM can replace the code of a loaded class, but it does not allow adding members to it. ModInjector runs Mixin as usual and then moves everything new out of the class: methods go to a generated class, and fields go to a separate storage. Code that uses them is redirected with `invokedynamic`. All changes are applied in one batch when the mod is ready.

The project has two parts:

- [`core`](core) runs inside the game: it reads the mod, applies mixins and connects the mod to Fabric Loader.
- [`native`](native) is a small library written with C++23 modules that starts the core and gives it access to JVMTI and HotSpot.

## Tests

The tests load the native library into a small Java program that stands for the game, so neither Minecraft nor a mod is needed:

```bash
cmake -G Ninja -S native -B build-tests -DMODINJECTOR_TESTS=ON
cmake --build build-tests
ctest --test-dir build-tests --output-on-failure
```

## Contributing

Bug reports and pull requests are welcome. When reporting a mod that does not load, please include its name and version, the game log and your operating system.

## Credits

- [twentybytes](https://github.com/twentybytes), author of [RuntimeFabricMod](https://github.com/MinecraftTechnologies/RuntimeFabricMod), which this project is based on
- [radioegor146](https://github.com/radioegor146), author of [jar-to-dll](https://github.com/radioegor146/jar-to-dll), where the idea comes from
- [rdbo](https://github.com/rdbo), author of [jnihook](https://github.com/rdbo/jnihook), used in early versions
- TheXSVV and pia1337, who helped with JNI

## License

ModInjector is available under the [MIT License](LICENSE).

This project is not affiliated with Mojang, Microsoft or FabricMC.
