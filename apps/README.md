# App schemas for TV Bridge 1.20

Each JSON file is one importable record. The TV has no built-in schemas.
To prepare one command locally, run `jq -s '{cmd:"import_app_schemas",schemas:.}' apps/*.json`.
Import replaces matching records. Export first to keep device-specific changes.
The device supplies missing version and timestamp fields. Inspect the imported records
with `list_app_schemas` and follow the [action protocol](../README.md#app-schemas-120).

| App | Starting point and evidence | Check before use |
| --- | --- | --- |
| Disney+ | Known search deep link and `type_text` | Confirm the link reaches a ready field and the result is a card. |
| Max | Tree search, Portuguese menu | Change Buscar to Search for English. Verify the menu and field timing. |
| Prime | Xiaomi has an empty tree. Run the separate [prime-busca shortcut](../shortcuts/prime-busca.json) and navigate manually to Search. | Register `prime-video` from the real grid. Check an empty query and starting cursor before search. |
| Netflix | Photo-based `netflix` keyboard, screenshots blocked, proof pending | Get a current photo and register the layout. Start manually in Search and verify focus with the person. |
| Claro tv+ | Tree input with key events disabled | Open Search manually and check focus. Record the actual package and menu labels. The sample only waits for a populated tree. |

The blind grids are separate device records. Neither grid is supplied here.
A package match or a stable frame cannot prove that Search is open.
For Prime, inspect the results **before** calling `openTitle`. The Xiaomi sequence
Right, Down, OK assumes a particular focus and result position and cannot match
the supplied title. Verify each move manually on a new layout. Only call `play`
after visually confirming that OK activates included playback. Stop if uncertain.
Never rent, buy or subscribe. Confirm the expected title via `state` even if a
session is playing. No end-to-end TCL flow has been verified.
