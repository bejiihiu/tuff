# Map band colour

A held map redraws one sixteenth of its image every tick. For every pixel of that band `MapItem.update`
samples the blocks under it and needs the colour most of them agree on. Vanilla counted those samples in a
`LinkedHashMultiset` and copied the multiset sorted by count, per pixel. Tuff counts them the same way in
two fixed arrays, on the same thread, at the same point of the tick. There is nothing to enable, nothing to
configure, and no result is deferred.

## What the band does

`MapItem.update` runs from `inventoryTick` for a map in the main hand. It picks the columns whose index
matches the holder's step (`imgX & 15 == step & 15`), or every remaining column once a previous column of
the same update changed a pixel - that is the cascade that lets a walking player's map catch up within one
tick. For each pixel it walks down the column until a block has a map colour, counts water depth, asks the
saved data about banners, and ends with one `MapColor` and a brightness.

The counting is the only part that changed:

| Before | Now |
| --- | --- |
| `LinkedHashMultiset.create()` per pixel | one `MapColorTally` per update, reset per pixel |
| `add(color)` / `add(color, weight)` | `add(color)` / `add(color, weight)` |
| `Iterables.getFirst(Multisets.copyHighestCountFirst(counts), NONE)` | `tally.dominant()` |

`MapColorTally` keeps the colours in the order they were first seen and a count per colour id. Colour ids
are `0..63` by construction - `MapColor` refuses anything outside that range - so the two arrays are the
whole id space and there is no growth path, no resize and no overflow check on the sample path. The arrays
are allocated once per update and reused for every pixel of the band.

## The winner is the same winner

The tie-break is the part that is easy to get wrong, so it is worth stating exactly. Vanilla's
`Multisets.copyHighestCountFirst` documents that it "puts the highest count first, with ties broken by the
iteration order of the original multiset", and `LinkedHashMultiset` iterates "according to when the first
occurrence of the element was added". The sort itself is stable, so equal counts keep that order. The winner
is therefore the first colour that reaches the highest count, not the largest id and not the last colour
seen.

`MapColorTally.dominant()` walks the colours in insertion order and only replaces the best on a strictly
greater count, which is the same rule. An empty pixel returns `MapColor.NONE`, which is what
`Iterables.getFirst` returned for an empty multiset. In practice a pixel is never empty - both branches of
the loop add at least one colour - but the branch is kept because it is free and it is the vanilla answer.

## Cost and gain

Per pixel the old path built a multiset (a linked hash map, its table, an entry and a count per distinct
colour) and then a sorted immutable copy of it (an entry array, a list view, an immutable multiset and its
own table): ten or more objects for work that is two array writes. A band is 1024 pixels, so a tick of a
held map built more than ten thousand objects, and a cascading map - a player walking, which redraws the
whole window - more than a hundred and sixty thousand. Those counts come from the object graph of the
vanilla path, not from a heap measurement on a live server; the band gate below is a model of the update.
The tally removes that whole layer; what a band still allocates is the two arrays and the tally itself.

The pixel's arithmetic - the water depth, the average area height, the brightness dither, the packed id -
is untouched, as are the chunk lookup and its ownership check, the banner check, the `synchronized` guard on
the map data and the throttling. The update packet is still assembled later, from the colours array, exactly
as before: nothing about how or when a client sees the map changed.

## Parity

Two gates cover the replacement.

The pixel gate runs fifty thousand generated pixels through both pickers - the multiset path and the tally -
with sample lists built so that ties are the normal case, including perfect ties, long runs at scale 16 and
one case in fifty that fills all sixty four ids. Colour and packed id must match, and so must the number of
distinct colours.

The band gate runs sixteen updates - one full cover of the 128 by 128 image - over a deterministic world,
comparing the whole colour array after every pass and the band sequence itself: a still world, a changing
world where the cascade must fire, a ceiling dimension (where a pixel has exactly one colour) and a scale
16 window. The second half of that gate is the cascade: because `foundConsecutiveChanges` feeds the next
band of the same update, one different pixel would move the rest of the window, so comparing the painted
bands catches a difference even if the final image happened to agree.

`MapItem.update` itself needs a loaded level, which a unit test cannot build, so the band gate drives a
modelled window and a contract test reads the applied source to hold the wiring: one tally per update, one
reset per pixel, three sample sites, one winner, and the guard, the rotation, the write and the banner check
still in place.
