# Orion: replacing every old screen

Goal (2026-12-04): the whole app on the new front end. Simplify, improve, remove what does nothing, and check on the phone
that every setting that stays has an effect and that games start.

## Order

- [ ] 1. In the game: new menu, new performance HUD, launch screen (hero art, status bottom left), task manager, controls
  - Seen working on the phone (Dead Space, 2026-12-04 and 12-05): launch screen, Back opens the menu, Resume, controls page
    with the virtual gamepad and "Edit this layout", HUD bar and panel, Tasks page, Screen page (stretch), exit
  - Built, not yet seen on the phone: GPU load sampled in slices, corner chooser as four arrows
  - Not yet tried on the phone: keyboard, pause, small window
- [ ] 2. First start: permissions and installing the Windows environment (built; not run on a phone, reinstalling wipes the
  system files and waits for the owner's yes)
- [ ] 3. One settings editor for containers and games (every option below), old dialogs removed (old dialog classes are
  gone; what is left of them is plain settings code; options not yet all checked on the phone)
- [x] 4. App settings, components, GPU drivers (reinstalling the system files and the VR switch not tried on a phone)
- [ ] 5. Controls: profiles, bindings, editor
  - Seen on the phone (12-05): layout list, duplicate, rename dialog, export, delete, ready-made list and adding one
  - Built, not yet seen on the phone: new editor, controller bindings screen (needs a controller)
- [ ] 6. Remove MainActivity, the old fragments, layouts, resources and unused libraries (done; left: ContentDialog,
  DebugDialog and their layouts, the VR activity decision, appcompat and preference)
- [ ] 7. Check every option on the phone; start every game in the library
  - 12-05: home-screen shortcut not tried; front-end export, container storage, Wine log channel search seen working

## Options (stored format stays compatible with existing containers and shortcuts)

| Setting | Stored as | Reaches the game through |
|---|---|---|
| Resolution | screenSize | X server and `explorer /desktop` |
| Surface format | eglConfig surfaceFormat | WRAPPER_SURFACE_FORMAT |
| Texture filter | eglConfig textureFilter | X server scaling |
| Software display | eglConfig softwareDisplay | MESA_VK_WSI_DEBUG=sw |
| Stretch to screen | fullscreenStretched | X server view |
| Direct3D | dxwrapper | DLLs in the prefix |
| DXML version, HUD, theme, frame limit | dxwrapperConfig dxml* | DLLs, DXMALI_HUD, DXMALI_HUD_THEME, DXMALI_FRAME_LIMIT |
| DXVK version, frame rate, async, async cache | dxwrapperConfig version, framerate, async, asyncCache | DLLs, DXVK_FRAME_RATE, DXVK_CONFIG, DXVK_ASYNC, DXVK_GPLASYNCCACHE |
| VKD3D version, feature level | dxwrapperConfig vkd3dVersion, vkd3dLevel | DLLs, VKD3D_FEATURE_LEVEL |
| DirectDraw wrapper | dxwrapperConfig ddrawrapper | DLLs, CNC_DDRAW_CONFIG_FILE |
| WineD3D: renderer, CSMT, strict math, offscreen mode, GPU name, video memory | dxwrapperConfig | WINE_D3D_CONFIG |
| Driver, Vulkan version, extension blacklist, GPU name, max memory, present mode, resource type, sync frame, present wait, passthrough | graphicsDriverConfig | WRAPPER_*, MESA_VK_WSI_* (passthrough is fixed by the Direct3D choice) |
| BCn: mode, cache, direct transcode, keep raw blocks, low memory, ASTC 12x12 | bcnConfig | ENABLE_BCN_COMPUTE, BCN_*, WRAPPER_EMULATE_BCN |
| Audio driver | audioDriver | audio component, registry |
| MIDI sound font | midiSoundFont | MIDI handler |
| Emulator, FEXCore version and preset, Box64 version and preset | emulator, fexcore*, box64* | DLLs, HODLL, FEX_* / BOX64_* |
| Processors (64- and 32-bit) | cpuList, cpuListWoW64 | process affinity |
| Locale | lc_all | LC_ALL |
| Startup services | startupSelection | service registry |
| Windows components, decoder | wincomponents | DLLs, overrides, WINE_USE_DMO |
| Desktop theme and background | desktopTheme | registry, wallpaper |
| Mouse warp | user.reg DirectInput | registry |
| Drives | drives | dosdevices links, bindings |
| Environment variables | envVars | environment |
| Block network | blockNetwork | FAKE_BLOCK_NET |
| Game: arguments, controls profile, touchscreen mode, relative mouse, dynamic joysticks | shortcut extras | command line, input |
| App: cursor lock, cursor speed, clipboard, open links on Android, pause in background, high refresh rate, thermal backoff, file provider, logs and channels, content list URL, reinstall system files, sound fonts, presets | preferences | |

## Candidates to remove

- "Graphics driver" choice with one entry ("Wrapper"): removed from the screens, value kept.
- Light theme: the app is black only.
- XR (Quest) settings and controller mapping: Quest has an Adreno GPU; to be decided with the removal of XrActivity.
- Old default environment variables that nothing on Mali reads (TU_DEBUG, DXVK_HUD in the default set): check against the
  shipped binaries before removing.

## Performance readings on the phone (checked 2026-12-04, MT6878, Android 15, no root)

Readable: CPU core clocks, /proc/meminfo, Android's battery, power and thermal-status APIs. Not readable: /proc/stat,
GPU load (mali/ged nodes), thermal zones. The HUD shows what can be read and nothing in place of the rest.
