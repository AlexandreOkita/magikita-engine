# Unreleased cards

Forge scripts for the new cards of the four Nauctis: The Sunken Realm precons (due 2027-02-05): Blood in the Water (cards 1-17
of the edition file), Terrors of the Abyss (18-33), Seal the Deal (34-45) and Merfolk Regiment (46-58). They are written from
leaked pictures. The Dockerfile copies this folder into the image as Forge's custom folder; `compose.yaml` mounts it over that
copy, so the local bridge reads the scripts as they are now.

- After changing a script, restart the local bridge; a deployed one needs a new image.
- `npx tsx scripts/import-leaks.ts` puts the cards, their pictures and the decks in the local database, and with
  `--production` in the one `.env` names. A card without a picture in `output/<deck>/` or `leaks/<deck>/` (named
  `NN-card-name.png`) gets a plain frame with its text. The pictures it makes, in `public/custom-cards/`, are committed: the site serves them.
- Deploy the bridge before importing to production: a bridge without these scripts refuses the decks.
- `LeakedCardsTest` covers every card.
- "Dives" is an effect that ends when the creature deals combat damage while attacking. The table marks it by its rules text,
  "This creature dives", so keep that wording. "Flow" is an ability from the hand.
- Forge has no "sea monster", so scripts list Kraken, Leviathan, Octopus, Serpent and Whale.
- `FirstCombat$` never holds on a beginning-of-combat trigger, which Forge checks before it counts the combat; Ruptra uses
  `ConditionFirstCombat$` on the effect instead.
- Diluvian Gyreblade's cost, {2}{W}, is covered in every picture here and comes from mtgoracle.gg. No photo of
  Turbulent Fields leaked: its text follows the Turbulent land cycle.
- A guess, to check against the released card: Vivien, Stranders' Hope starts at loyalty 5 (cut off in every photo).
- Delete this folder, its edition, the mount and the Dockerfile's copy once the pinned Forge ships the real scripts.
