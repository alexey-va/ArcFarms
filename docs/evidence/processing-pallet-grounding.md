# Processing pallet contact

The delivered product in the Spawn profile is `elitecreatures:dungeon_wood_box`,
`PAPER/11827`. Its resolved model is `elitecreatures:dungeon_decoration_v1/dungeon_wood_box`.
The analyzer reported model SHA-256 `ebe494036551016e6e24c9b3840f18cbc8af09eae20afaf4477bd034f9d581c8`.
The archived 1.21.11 client pack used for the texture has SHA-256
`0a65fb0db3d11bc20e7b00af6700327ee1714449a95026628c1efca3c8edd1c1`.
The active client pack was not observed.

Run this example for the first box relative to a level pallet anchor. Set
`IA` to the Spawn ItemsAdder root and `PACK` to the released client archive.

```sh
tool="$HOME/.codex/skills/itemsadder-item-display-grounding/scripts"
python3 -B "$tool/analyze_itemsadder_display.py" --itemsadder-root "$IA" \
  --resource-pack "$PACK" --item-id elitecreatures:dungeon_wood_box \
  --context fixed --scale 0.8,0.8,0.8 --yaw 0 \
  --entity-position=-0.5,0.65,-0.45 --surface-y 0.25 --output box.json --report
python3 -B "$tool/render_itemsadder_display.py" box.json --output box.html
```

The item uses FIXED, the native Y+180° base, identity entity rotations,
zero translation and uniform scale 0.8. The local bounds are ±0.45 on X,
±0.40 on Y and ±0.40 on Z. The bottom support corners are ±0.35 on X and Z.
`FarmProcessingPallet` places the top of its five display boards exactly 0.25
blocks above the saved contact point. At yaw zero the box centres lie at
X = ±0.50 and Z = ±0.45. Their supports land on the boards at absolute X
0.15 and 0.85. Higher layers rest on the preceding boxes at increments of 0.80.

All 16 slots at yaw 0°, 90°, −90° and −180° were evaluated using the analyzer's
`analyze_model` function with the corresponding rotated centres and contact
planes. All 64 placements were grounded with absolute residual below 0.0001
blocks. The check covers the authored pallet and stack, without making a claim
about terrain under an administrator's saved anchor.
