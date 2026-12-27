package forge.game.undo;

import com.google.common.collect.Multimap;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.Table;
import forge.trackable.TrackableProperty;
import forge.trackable.TrackableObject;
import forge.game.card.CardView;
import forge.game.spellability.SpellAbilityView;
import forge.game.card.Card;
import forge.game.card.CardState;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.Spell;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityVariables;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reflective, in-place snapshot of the live game object graph. Game thread only.
 *
 *  - primitive fields are read with typed getters into long[] (no boxing),
 *  - final fields are walked but not stored (they are never restored anyway),
 *  - a {@link Recorder} keeps the latest snapshot of every object and a new capture reuses (shares) the previous
 *    snapshot of any object that did not change,
 *  - a history of mementos is kept as <b>reverse deltas</b>: the recorder holds the full current state once, and
 *    older mementos retain compact old-field patches / sequence splices when those are smaller than full snapshots;
 *    objects that disappear still retain a full snapshot so they can be brought back. History therefore costs memory
 *    in proportion to what changed, not to the size of the game,
 *  - every byte the history pins is counted ({@link Recorder#liveBytes()}, {@link #retainedBytes()}) so the caller
 *    can keep it under a heap budget,
 *  - scratch buffers are reused but never kept when they grew large, and a failed capture resets the recorder
 *    instead of leaving it half updated.
 *
 * Restoring is last-in-first-out: {@link Recorder#restoreTo} can go back to the newest memento or to any older one that
 * is still in the chain, and refuses (returns false, touches nothing) for anything else.
 */
public final class GameMemento {
    private static final String[] WALK = { "forge.game.", "forge.trackable.", "forge.card.CardType" };
    private static final String[] SKIP = { "forge.game.undo.", "forge.game.event.", "forge.game.Match",
            "forge.game.GameRules", "forge.game.GameLog", "forge.game.player.PlayerController",
            "forge.game.player.RegisteredPlayer" };

    private enum Kind { LEAF, OBJECT, ARRAY, COLLECTION, MAP, MULTIMAP, TABLE }

    private static final int P_REF = 0, P_INT = 1, P_LONG = 2, P_BOOL = 3, P_DOUBLE = 4, P_FLOAT = 5,
            P_BYTE = 6, P_SHORT = 7, P_CHAR = 8;

    private static final Object[] NO_OBJECTS = new Object[0];
    private static final long[] NO_LONGS = new long[0];
    // Standalone snapshots never apply history deltas to their field arrays.
    private static final long[] DEFAULT_VARIABLE_FLAGS = new long[25];
    static { DEFAULT_VARIABLE_FLAGS[20] = 1L; } // optionalBoolean
    private static final int[] NO_INTS = new int[0];
    private static final Snap[] NO_SNAPS = new Snap[0];
    private static final HistoryData[] NO_DELTAS = new HistoryData[0];
    private static final Node[] NO_NODES = new Node[0];

    /** Pessimistic heap cost of a registry entry (Node + map slots), of one delta entry, and of a memento shell. */
    static final long NODE_BYTES = 64, ENTRY_BYTES = 16, MEMENTO_BYTES = 96;
    /** Scratch buffers that grew beyond this many slots are dropped after a capture instead of kept (phones). */
    private static final int MAX_KEPT_SCRATCH = 1 << 16;
    private static final int INITIAL_SCRATCH = 1024;

    private static final Map<Class<?>, Kind> KINDS = new ConcurrentHashMap<>();

    // What MultimapBuilder makes for list values: a nested Guava class that owns its entries, unlike the views
    // computeKind leaves out by their name. Zone keeps the cards that entered it this turn in one.
    private static final Class<?> BUILT_LIST_MULTIMAP = MultimapBuilder.hashKeys().arrayListValues().build().getClass();
    private static final Map<Class<?>, ClassInfo> INFOS = new ConcurrentHashMap<>();
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
    private static final ThreadLocal<Recorder> STANDALONE = ThreadLocal.withInitial(Recorder::new);

    // snapshot data

    private abstract static class HistoryData {
        abstract long bytes();
    }

    private abstract static class Snap extends HistoryData {
        /** Estimated heap held by this snapshot (pessimistic: 8 bytes per slot). */
    }

    private static long arr(int n) { return n == 0 ? 0L : 16L + 8L * n; }   // empty arrays are shared constants

    /** Non-final fields of one object: references in refs[], primitives (as raw bits) in prims[]. */
    private static final class ObjSnap extends Snap {
        final ClassInfo ci; final Object[] refs; final long[] prims;
        ObjSnap(ClassInfo ci, Object[] refs, long[] prims) { this.ci = ci; this.refs = refs; this.prims = prims; }
        @Override long bytes() { return 24L + arr(refs.length) + arr(prims.length); }
    }

    /** Contents of an object array / collection / map (k,v,k,v..) / multimap (k,v,..) / table (r,c,v,..). */
    private static class SeqSnap extends Snap {
        final Object[] items;
        SeqSnap(Object[] items) { this.items = items; }
        @Override long bytes() { return 16L + arr(items.length); }
    }

    // A standalone property snapshot is immutable. Keys are enum leaves,
    // and the runtime classes of the saved values cannot change. Keep the
    // mask with its own array so a later put or live view cannot reuse it.
    private static final class PropertySnap extends SeqSnap {
        final long children;

        PropertySnap(Object[] items) {
            super(items);
            long mask = 0;
            for (int i = 1; i < items.length; i += 2) {
                Object value = items[i];
                if (value != null && kindOf(value.getClass()) != Kind.LEAF) mask |= 1L << (i >>> 1);
            }
            children = mask;
        }

        @Override long bytes() { return super.bytes() + Long.BYTES; }
    }

    // Used only for one-off captures. No history delta can write into it.
    private static final SeqSnap EMPTY_SEQUENCE = new SeqSnap(NO_OBJECTS);

    /** An ordinary EnumMap until a one-shot capture records its entries.
     * Only the private, immutable standalone snapshot can be shared. History
     * deltas can edit their arrays in place and must never be installed here. */
    private static final class PropertyMap extends EnumMap<TrackableProperty, Object> {
        private static final long serialVersionUID = 1L;
        private transient SeqSnap saved;
        private transient boolean escaped;

        PropertyMap() { super(TrackableProperty.class); }

        // A caller can retain a live view and change it later without going
        // through put/remove. Once exposed, use ordinary snapshots permanently.
        private void expose() { escaped = true; saved = null; }
        @Override public Set<TrackableProperty> keySet() { expose(); return super.keySet(); }
        @Override public Collection<Object> values() { expose(); return super.values(); }
        @Override public Set<Map.Entry<TrackableProperty, Object>> entrySet() {
            expose();
            return super.entrySet();
        }

        private Set<Map.Entry<TrackableProperty, Object>> snapshotEntries() {
            return super.entrySet();
        }

        // Preserve the plain map format for serialized views.
        private Object writeReplace() { return new EnumMap<>(this); }

        @Override public Object put(TrackableProperty key, Object value) {
            Object old = super.put(key, value);
            if (old != value || value == null) { saved = null; }
            return old;
        }
        @Override public Object remove(Object key) {
            int before = size();
            Object old = super.remove(key);
            if (size() != before) { saved = null; }
            return old;
        }
        @Override public void clear() { saved = null; super.clear(); }
        @Override public void putAll(Map<? extends TrackableProperty, ?> m) {
            saved = null;
            super.putAll(m);
        }
    }

    public static Map<TrackableProperty, Object> newViewProperties() {
        return new PropertyMap();
    }

    /** A detached spell view normally holds just a host and a description.
     * Avoid a full TrackableProperty array for each ability on each last-known
     * copy. Expand once on map exposure, iteration, or an uncommon key. */
    private static final class SpellProperties extends AbstractMap<TrackableProperty, Object>
            implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
        private Object host, description, prompt, spell;
        private PropertyMap expanded;

        PropertyMap expand() {
            if (expanded == null) {
                PropertyMap map = new PropertyMap();
                if (host != null) map.put(TrackableProperty.HostCard, host);
                if (description != null) map.put(TrackableProperty.Description, description);
                if (prompt != null) map.put(TrackableProperty.PromptIfOnlyPossibleAbility, prompt);
                if (spell != null) map.put(TrackableProperty.SA_IsSpell, spell);
                expanded = map;
                host = description = prompt = spell = null;
            }
            return expanded;
        }

        @Override public Object get(Object key) {
            if (expanded != null) return expanded.get(key);
            if (key == TrackableProperty.HostCard) return host;
            if (key == TrackableProperty.Description) return description;
            if (key == TrackableProperty.PromptIfOnlyPossibleAbility) return prompt;
            if (key == TrackableProperty.SA_IsSpell) return spell;
            return null;
        }
        @Override public Object put(TrackableProperty key, Object value) {
            if (expanded != null || value == null) return expand().put(key, value);
            Object old = get(key);
            if (key == TrackableProperty.HostCard) host = value;
            else if (key == TrackableProperty.Description) description = value;
            else if (key == TrackableProperty.PromptIfOnlyPossibleAbility) prompt = value;
            else if (key == TrackableProperty.SA_IsSpell) spell = value;
            else return expand().put(key, value);
            return old;
        }
        @Override public Object remove(Object key) {
            if (expanded != null) return expanded.remove(key);
            Object old = get(key);
            if (key == TrackableProperty.HostCard) host = null;
            if (key == TrackableProperty.Description) description = null;
            if (key == TrackableProperty.PromptIfOnlyPossibleAbility) prompt = null;
            if (key == TrackableProperty.SA_IsSpell) spell = null;
            return old;
        }
        @Override public Set<Entry<TrackableProperty, Object>> entrySet() { return expand().entrySet(); }
        private Object writeReplace() { return new EnumMap<>(expand()); }
    }

    public static Map<TrackableProperty, Object> newSpellProperties() {
        return new SpellProperties();
    }
    public static Map<TrackableProperty, Object> exposeProperties(Map<TrackableProperty, Object> props) {
        return props instanceof SpellProperties p ? p.expand() : props;
    }

    private static final class PrimArrSnap extends Snap {
        final Object copy;
        PrimArrSnap(Object copy) { this.copy = copy; }
        @Override long bytes() {
            final int w = copy instanceof long[] || copy instanceof double[] ? 8
                    : copy instanceof int[] || copy instanceof float[] ? 4
                    : copy instanceof short[] || copy instanceof char[] ? 2 : 1;
            return 32L + (long) Array.getLength(copy) * w;
        }
    }

    /** Compact reverse patch; the recorder keeps one complete snapshot for the current state. */
    private abstract static class UndoDelta extends HistoryData {
        abstract Snap restore(Snap current);

        static HistoryData between(final Snap old, final Snap current) {
            if (old instanceof ObjSnap before && current instanceof ObjSnap after && before.ci == after.ci) {
                int nr = 0, np = 0;
                for (int i = 0; i < before.refs.length; i++) {
                    if (before.refs[i] != after.refs[i]) { nr++; }
                }
                for (int i = 0; i < before.prims.length; i++) {
                    if (before.prims[i] != after.prims[i]) { np++; }
                }
                if (ObjDelta.estimatedBytes(nr, np) >= old.bytes()) {
                    return old;
                }
                final int[] refIndexes = nr == 0 ? NO_INTS : new int[nr];
                final Object[] oldRefs = nr == 0 ? NO_OBJECTS : new Object[nr];
                final int[] primIndexes = np == 0 ? NO_INTS : new int[np];
                final long[] oldPrims = np == 0 ? NO_LONGS : new long[np];
                for (int i = 0, r = 0; i < before.refs.length; i++) {
                    if (before.refs[i] != after.refs[i]) { refIndexes[r] = i; oldRefs[r++] = before.refs[i]; }
                }
                for (int i = 0, p = 0; i < before.prims.length; i++) {
                    if (before.prims[i] != after.prims[i]) { primIndexes[p] = i; oldPrims[p++] = before.prims[i]; }
                }
                return new ObjDelta(before.ci, refIndexes, oldRefs, primIndexes, oldPrims);
            }
            if (old instanceof SeqSnap before && current instanceof SeqSnap after) {
                int prefix = 0;
                final int common = Math.min(before.items.length, after.items.length);
                while (prefix < common && before.items[prefix] == after.items[prefix]) prefix++;
                int suffix = 0;
                while (suffix < before.items.length - prefix && suffix < after.items.length - prefix
                        && before.items[before.items.length - 1 - suffix]
                        == after.items[after.items.length - 1 - suffix]) suffix++;
                final int middleLength = before.items.length - prefix - suffix;
                if (32L + arr(middleLength) >= old.bytes()) {
                    return old;
                }
                final Object[] oldMiddle = middleLength == 0 ? NO_OBJECTS
                        : Arrays.copyOfRange(before.items, prefix, prefix + middleLength);
                return new SeqDelta(prefix, suffix, before.items.length, oldMiddle);
            }
            return old;
        }
    }

    private static final class ObjDelta extends UndoDelta {
        final ClassInfo ci;
        final int[] refIndexes;
        final Object[] oldRefs;
        final int[] primIndexes;
        final long[] oldPrims;
        ObjDelta(ClassInfo ci, int[] refIndexes, Object[] oldRefs, int[] primIndexes, long[] oldPrims) {
            this.ci = ci; this.refIndexes = refIndexes; this.oldRefs = oldRefs;
            this.primIndexes = primIndexes; this.oldPrims = oldPrims;
        }
        @Override Snap restore(Snap current) {
            if (!(current instanceof ObjSnap now) || now.ci != ci) {
                throw new IllegalStateException("object snapshot kind changed");
            }
            // A changed current snapshot is owned by its registry Node. Older mementos retain
            // the previous snapshot (or its reverse patch), never this newly captured snapshot.
            // Restore in place to avoid cloning the object's complete field arrays on every undo.
            for (int i = 0; i < refIndexes.length; i++) { now.refs[refIndexes[i]] = oldRefs[i]; }
            for (int i = 0; i < primIndexes.length; i++) { now.prims[primIndexes[i]] = oldPrims[i]; }
            return now;
        }
        private static long intArrayBytes(int n) { return n == 0 ? 0L : 16L + 4L * n; }
        private static long longArrayBytes(int n) { return n == 0 ? 0L : 16L + 8L * n; }
        static long estimatedBytes(int refs, int prims) {
            return 32L + intArrayBytes(refs) + arr(refs) + intArrayBytes(prims) + longArrayBytes(prims);
        }
        @Override long bytes() { return estimatedBytes(oldRefs.length, oldPrims.length); }
    }

    private static final class SeqDelta extends UndoDelta {
        final int prefix, suffix, oldLength;
        final Object[] oldMiddle;
        SeqDelta(int prefix, int suffix, int oldLength, Object[] oldMiddle) {
            this.prefix = prefix; this.suffix = suffix; this.oldLength = oldLength; this.oldMiddle = oldMiddle;
        }
        @Override Snap restore(Snap current) {
            if (!(current instanceof SeqSnap now)) {
                throw new IllegalStateException("sequence snapshot kind changed");
            }
            // Most list edits preserve length. Restore just the changed middle in place instead
            // of allocating a replacement array for the entire collection.
            if (now.items.length == oldLength) {
                if (oldMiddle.length > 0) {
                    System.arraycopy(oldMiddle, 0, now.items, prefix, oldMiddle.length);
                }
                return now;
            }
            final Object[] items = oldLength == 0 ? NO_OBJECTS : new Object[oldLength];
            if (prefix > 0) System.arraycopy(now.items, 0, items, 0, prefix);
            if (oldMiddle.length > 0) System.arraycopy(oldMiddle, 0, items, prefix, oldMiddle.length);
            if (suffix > 0) System.arraycopy(now.items, now.items.length - suffix, items, oldLength - suffix, suffix);
            return new SeqSnap(items);
        }
        @Override long bytes() { return 32L + arr(oldMiddle.length); }
    }

    private static final class ClassInfo {
        final Field[] fields;      // every non-static field of the forge.* part of the hierarchy
        final int[] pk;            // P_REF or a primitive kind, per field
        final boolean[] stored;    // false for final fields: walked, but not stored or restored
        final int nRefs, nPrims;   // number of stored reference / primitive fields
        final Field[] storedRefFields;
        final VarHandle[] storedRefVh;
        final Field[] storedPrimFields;
        final VarHandle[] storedPrimVh;
        final int[] storedPrimKind;
        final Field[] finalRefFields;
        final VarHandle[] finalRefVh;

        final boolean variableLayout;
        final UndoCheck check;

        @FunctionalInterface
        private interface UndoCheck {
            boolean matches(Object target, Object[] refs, long[] prims);
        }

        // Check the complete sequence, including inherited fields. Extra
        // fields and unknown reflection orders keep the generic writer.
        private UndoCheck checkFor(Class<?> c) {
            if (c == Card.class
                    && matches(storedRefFields, "game currentState currentStateName gamePieceType castFrom castSA hauntedBy "
                            + "devouredCards exploitedCards delvedCards imprintedCards exiledCards encodedCards "
                            + "gainControlTargets chosenCards mergedCards mustBlockCards blockedThisTurn "
                            + "blockedByThisTurn untilLeavesBattlefield encoding cloneOrigin haunting effectSource "
                            + "pairedWith meldedWith mergedTo effectSourceAbility tokenSpawningAbility "
                            + "entityAttachedTo changedCardKeywordsByWord mayPlay flipResult storedRolls "
                            + "copiedPermanent preparedEffect suspectedStatic manifestedSA cloakedSA unlockedRooms "
                            + "unlockAbilities crewedByThisTurn saddledByThisTurn phasedOut exertedByPlayer "
                            + "detainedByPlayer targetedFromThisTurn newPTText newPTCharacterDefining newPT boostPT "
                            + "damageHistory damage turnInController xManaCostPaidByColor owner controller "
                            + "tempControllers originalText text chosenType chosenType2 notedTypes chosenColors "
                            + "markedColor chosenName chosenNumber chosenPlayer promisedGift protectingPlayer "
                            + "chosenEvenOdd chosenDirection chosenMode currentRoom sector chosenSector chosenMap "
                            + "exiledWith exiledBy exiledSA goad leavePlayCommandList commandQueues currentZone "
                            + "savedLastKnownZone combatLKI overlayText numberTurnActivations numberGameActivations "
                            + "numberAbilityResolved modeHistory shieldCounterReplaceDamage "
                            + "shieldCounterReplaceDestroy stunCounterReplaceUntap finalityCounterReplaceDying "
                            + "stickers sheetStickers perpetual storedTraits name attachedCards counters "
                            + "damageReceivedThisTurn damageReceivedLastTurn")
                    && matches(storedPrimFields, "isCommander canMoveToCommandZone startsGameInPlay drawnThisTurn foughtThisTurn "
                            + "enlistedThisCombat startedTheTurnUntapped cameUnderControlSinceLastUpkeep tapped "
                            + "tappedThisTurn sickness collectible tokenCard unearthed ringbearer monstrous "
                            + "harnessed renowned solved tributed foretold foretoldCostByEffect plotted specialized "
                            + "timesCrewedThisTurn saddled timesSaddledThisTurn visitedThisTurn classLevel "
                            + "discarded surveilled milled flipped facedown turnedFaceUpThisTurn backside "
                            + "directlyPhasedOut wontPhaseInNormal usedToPayCost isEmblem isBoon exertThisTurn "
                            + "worldTimestamp bestowTimestamp transformedTimestamp prototypeTimestamp "
                            + "mutatedTimestamp timesMutated gameTimestamp layerTimestamp "
                            + "hasBeenDealtDeathtouchDamage hasBeenDealtExcessDamageThisTurn "
                            + "excessDamageThisTurnAmount shieldCount regeneratedThisTurn turnInZone "
                            + "controllerTimestamp sprocket lkiCMC renderForUi planeswalkerAbilityActivated "
                            + "planeswalkerActivationLimitUsed intensity id")) {
                return (o, r, p) -> ((Card) o).matchesCardUndo(r, p);
            }
            if (c == CardState.class
                    && matches(storedRefFields, "name type changedType manaCost perpetualAdjustedManaCost color oracleText "
                            + "functionalVariantName flavorName basePowerString baseToughnessString baseLoyalty "
                            + "baseDefense intrinsicKeywords attractionLights triggers replacementEffects "
                            + "staticAbilities staticCache replacementCacheRules replacementCacheNoRules imageKey "
                            + "sVars abilityForTrigger cachedKeywords rarity setCode landAbility auraAbility "
                            + "permanentAbility landManaAbilities loyaltyRep defenseRep sagaRep adventureRep "
                            + "omenRep vengeanceRep manifestUp cloakUp landTraitChanges")
                    && matches(storedPrimFields, "basePower baseToughness staticAbilitiesVersion replacementEffectsVersion "
                            + "ownReplacementTypeFlags")) {
                return (o, r, p) -> ((CardState) o).matchesCardStateUndo(r, p);
            }
            if (c == SpellAbilityView.class || c == CardView.class || c == CardView.CardStateView.class) {
                boolean card = c == CardView.class;
                boolean state = c == CardView.CardStateView.class;
                if (matches(storedRefFields, (card ? "zoneText " : "") + "tracker consumers")
                        && matches(storedPrimFields, (state ? "foilIndexOverride " : "") + "version copyingProps")
                        && (!card || storedRefFields[0].getDeclaringClass() == c)
                        && (!state || storedPrimFields[0].getDeclaringClass() == c)) {
                    return (o, r, p) -> ((TrackableObject) o).matchesViewUndo(r, p);
                }
                return null;
            }
            if (!SpellAbility.class.isAssignableFrom(c)) return null;
            // Only these exact prefixes are understood by the direct checks.
            // Unknown subclass fields or a different order use the generic path.
            boolean sub = c == AbilitySub.class;
            boolean spell = Spell.class.isAssignableFrom(c);
            if (sub && (storedRefFields.length == 0 || storedRefFields[0].getDeclaringClass() != AbilitySub.class)) return null;
            if (spell && (storedPrimFields.length == 0 || storedPrimFields[0].getDeclaringClass() != Spell.class)) return null;
            if (matches(storedRefFields, (sub ? "parent " : "")
                            + "originalDescription description originalStackDescription stackDescription "
                            + "activatingPlayer targetingPlayer choosingPlayer controlledByPlayer manaCostBeingPaid "
                            + "grantorOriginal grantorStatic splicedCards triggerObj replacementEffect altCost "
                            + "optionalCosts optionalKeywordAmount payCosts restrictions conditions subAbility "
                            + "additionalAbilities additionalAbilityLists api payingMana paidAbilities "
                            + "xManaCostPaid paidLists triggeringObjects replacingObjects chosenList "
                            + "sacrificedAsOffering sacrificedAsEmerge maxWaterbend manaPart targetRestrictions "
                            + "targetChosen dividedValue view mayPlay lastStateBattlefield lastStateGraveyard "
                            + "damageMap preventMap counterTable changeZoneTable loseLifeMap name hostCard "
                            + "cardState keyword originalMapParams mapParams sVars intrinsicChangedTextColors "
                            + "intrinsicChangedTextTypes changedTextColors changedTextTypes")
                    && matches(storedPrimFields, (spell ? "castFaceDown " : "")
                            + "id spentPhyrexian paidLifeAmount basicSpell optionalTrigger aftermath skip undoable "
                            + "isCopied mayChooseNewTargets isCastFromPlayEffect intrinsic suppressed")) {
                if (sub) return (o, r, p) -> ((AbilitySub) o).matchesSubUndo(r, p);
                if (spell) return (o, r, p) -> ((Spell) o).matchesSpellUndo(r, p);
                return (o, r, p) -> ((SpellAbility) o).matchesSpellAbilityUndo(r, p);
            }
            return null;
        }

        // Reflection order is unspecified. Only use the direct comparisons
        // when the complete list matches, with no additional subclass fields.
        private static boolean matchesVariables(Field[] fields, String expected) {
            for (Field f : fields) {
                if (f.getDeclaringClass() != SpellAbilityVariables.class) { return false; }
            }
            return matches(fields, expected);
        }

        private static boolean matches(Field[] fields, String expected) {
            StringJoiner names = new StringJoiner(" ");
            for (Field f : fields) {
                names.add(f.getName());
            }
            return expected.equals(names.toString());
        }

        ClassInfo(Class<?> c) {
            final List<Field> out = new ArrayList<>();
            for (Class<?> t = c; t != null && t.getName().startsWith("forge."); t = t.getSuperclass()) {
                for (Field f : t.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) { continue; }
                    // Both proofs are invalidated on restore. In particular
                    // a mutable table exposed by a later branch stays exposed.
                    if (t == Card.class && (f.getName().equals("replacementMisses")
                            || f.getName().equals("validatedStatics"))) { continue; }
                    f.setAccessible(true);
                    out.add(f);
                }
            }
            fields = out.toArray(new Field[0]);
            pk = new int[fields.length];
            stored = new boolean[fields.length];
            int r = 0, p = 0, fr = 0;
            for (int i = 0; i < fields.length; i++) {
                pk[i] = primKind(fields[i].getType());
                stored[i] = !Modifier.isFinal(fields[i].getModifiers());
                if (stored[i]) {
                    if (pk[i] == P_REF) { r++; } else { p++; }
                } else if (pk[i] == P_REF) {
                    fr++;
                }
            }
            nRefs = r;
            nPrims = p;
            storedRefFields = r == 0 ? new Field[0] : new Field[r];
            storedRefVh = r == 0 ? new VarHandle[0] : new VarHandle[r];
            storedPrimFields = p == 0 ? new Field[0] : new Field[p];
            storedPrimVh = p == 0 ? new VarHandle[0] : new VarHandle[p];
            storedPrimKind = p == 0 ? NO_INTS : new int[p];
            finalRefFields = fr == 0 ? new Field[0] : new Field[fr];
            finalRefVh = fr == 0 ? new VarHandle[0] : new VarHandle[fr];
            int ri = 0, pi = 0, fri = 0;
            for (int i = 0; i < fields.length; i++) {
                final Field f = fields[i];
                VarHandle vh = null;
                try {
                    vh = MethodHandles.privateLookupIn(f.getDeclaringClass(), LOOKUP).unreflectVarHandle(f);
                } catch (Throwable ignored) {
                    vh = null;
                }
                if (stored[i]) {
                    if (pk[i] == P_REF) {
                        storedRefFields[ri] = f;
                        storedRefVh[ri] = vh;
                        ri++;
                    } else {
                        storedPrimFields[pi] = f;
                        storedPrimVh[pi] = vh;
                        storedPrimKind[pi] = pk[i];
                        pi++;
                    }
                } else if (pk[i] == P_REF) {
                    finalRefFields[fri] = f;
                    finalRefVh[fri] = vh;
                    fri++;
                }
            }
            check = checkFor(c);
            variableLayout = SpellAbilityVariables.class.isAssignableFrom(c) && fr == 0
                    && matchesVariables(storedRefFields, "zone phases gameTypes activator limitToCheck gameLimitToCheck isPresent isPresent2 "
                            + "presentCompare presentCompare2 presentDefined presentDefined2 playerDefined "
                            + "playerContains presentZones sVarToCheck sVarToCheck2 sVarOperator sVarOperator2 "
                            + "sVarOperand sVarOperand2 lifeTotal lifeAmount noDifferentColors manaSpent "
                            + "manaNotSpent chosenColors targetValidTargeting classLevel classLevelOperator")
                    && matchesVariables(storedPrimFields, "firstCombatOnly afterBlockersOnly sorcerySpeed instantSpeed opponentTurn "
                            + "playerTurn threshold metalcraft delirium hellbent revolt blessing enduringStory "
                            + "solved targetsSingleTarget kicked kicked1 kicked2 altCostPaid optionalCostPaid "
                            + "optionalBoolean surgeCostPaid bargain teamwork foretold");
        }
    }

    /** One tracked object and its latest snapshot. */
    private static final class Node {
        final Object obj; final Kind kind; final boolean isObj;   // isObj: plain game object (fields); otherwise a container / array
        Snap snap; int gen;
        int idx;                                 // position in the recorder's dense objs[] / conts[] array
        Node(Object obj, Kind kind) { this.obj = obj; this.kind = kind; this.isObj = kind == Kind.OBJECT; }
    }

    // the memento itself

    // Full form (standalone mementos from capture(Object) / captureStandalone): every object and its snapshot.
    // Partitioned in-place at capture time: [0 .. nObjs-1] are ObjSnap, [nObjs .. targets.length-1] are containers.
    Object[] targets = NO_OBJECTS;   // package-private for tests
    Snap[] snaps = NO_SNAPS;
    private Kind[] targetKinds;
    private int nObjs = -1;

    // Delta form (mementos from Recorder.capture): the state lives in the recorder; this holds the way back.
    private Recorder owner;
    private GameMemento next;                    // the memento captured right after this one, null for the newest
    private Node[] undoNodes = NO_NODES;         // objects that differ between this state and the next one ...
    private HistoryData[] undoDeltas = NO_DELTAS; // ... old snapshot or compact reverse patch (null = new object)
    private long undoBytes;
    private int size;                            // objects in the graph at capture time
    /** Estimated bytes allocated while this memento was captured; not an exact JVM peak measurement. */
    private long captureBytes;

    public final List<String> problems = new ArrayList<>();

    private GameMemento() { }

    /** One-off capture, independent of any recorder (full form). Prefer {@link Recorder#capture} for history. */
    public static GameMemento capture(Object root) {
        return STANDALONE.get().captureFresh(root);
    }

    /**
     * Can the next sibling use this exact standalone snapshot? The root
     * and every mutable edge must still have the same identity, including
     * collection order. Final edges are fixed but their targets are still
     * checked. Compare without restoring anything or clearing card proofs.
     */
    public boolean matchesCurrent(Object root) {
        if (owner != null || nObjs <= 0 || targets[0] != root || !problems.isEmpty()) return false;
        try {
            for (int i = 0; i < nObjs; i++) {
                if (!sameFields(targets[i], (ObjSnap) snaps[i])) return false;
            }
            for (int i = nObjs; i < targets.length; i++) {
                Object c = targets[i];
                Snap s = snaps[i];
                if (s == EMPTY_SEQUENCE && knownEmpty(c)) continue;
                if (s instanceof PrimArrSnap p) {
                    if (c instanceof double[] || c instanceof float[] || !samePrimArray(c, p.copy)) return false;
                    continue;
                }
                Object[] items = ((SeqSnap) s).items;
                if (c instanceof SpellProperties properties) c = properties.expand();
                if (c instanceof PropertyMap map && map.saved == s) continue;
                // A custom iterator can disagree with size(), indexed access
                // or entrySet(). Let a regular capture handle unknown types.
                if (targetKinds[i] != Kind.ARRAY && !(c instanceof EnumSet<?>)
                        && !ComparableContainers.TYPES.contains(c.getClass())) return false;
                boolean same = switch (targetKinds[i]) {
                    case ARRAY -> sameItems(items, (Object[]) c, ((Object[]) c).length);
                    case MAP -> sameMap((Map<?, ?>) c, items);
                    case MULTIMAP -> sameMultimap((Multimap<?, ?>) c, items);
                    case TABLE -> sameTable((Table<?, ?, ?>) c, items);
                    case COLLECTION -> sameElements((Collection<?>) c, items);
                    default -> false;
                };
                if (!same) return false;
            }
            return true;
        } catch (IllegalAccessException | RuntimeException ex) {
            return false;
        }
    }

    private static final class ComparableContainers {
        static final Set<Class<?>> TYPES = Set.of(
                HashMap.class, LinkedHashMap.class, TreeMap.class, IdentityHashMap.class, EnumMap.class,
                ConcurrentHashMap.class, forge.game.card.ActivationTable.class,
                ArrayList.class, LinkedList.class, ArrayDeque.class, Stack.class,
                HashSet.class, LinkedHashSet.class, TreeSet.class, java.util.concurrent.LinkedBlockingDeque.class,
                com.google.common.collect.HashMultiset.class, com.google.common.collect.ArrayListMultimap.class,
                BUILT_LIST_MULTIMAP,
                com.google.common.collect.HashBasedTable.class, com.google.common.collect.TreeBasedTable.class,
                PropertyMap.class, forge.util.collect.FSnapshotTable.class, forge.util.collect.FCollection.class,
                forge.game.card.CardCollection.class, forge.game.player.PlayerCollection.class,
                forge.game.card.CardChangedWords.class, forge.game.card.CardZoneTable.class,
                forge.game.GameEntityCounterTable.class, forge.game.GameEntityViewMap.class,
                forge.game.spellability.TargetChoices.class, forge.trackable.TrackableCollection.class,
                SpellAbility.AbilityObjects.class, SpellAbility.KeywordAmounts.class, SpellAbility.PaidLists.class);
    }

    private static boolean sameFields(Object o, ObjSnap s) throws IllegalAccessException {
        ClassInfo ci = s.ci;
        if (ci.check != null) return ci.check.matches(o, s.refs, s.prims);
        if (ci.variableLayout) return ((SpellAbilityVariables) o).matchesUndoFields(s.refs, s.prims);
        for (int i = 0; i < s.refs.length; i++) {
            if (ci.storedRefFields[i].get(o) != s.refs[i]) return false;
        }
        for (int i = 0; i < s.prims.length; i++) {
            if (readPrim(ci.storedPrimFields[i], ci.storedPrimKind[i], o) != s.prims[i]) return false;
        }
        return true;
    }

    /** Number of objects in the graph this memento describes (for logging / tuning). */
    public int objectCount() { return owner != null ? size : targets.length; }

    /** Entries in this memento's reverse delta (0 for the full form and for the newest memento). */
    public int deltaSize() { return undoNodes.length; }

    /** Estimated heap this memento pins on top of what the recorder holds for the current state. */
    public long retainedBytes() {
        if (owner != null) { return MEMENTO_BYTES + undoBytes; }
        return MEMENTO_BYTES + ((long) targets.length + snaps.length) * 8L;
    }

    /** Package-private so UndoManager can budget standalone rollback snapshots. */
    long captureBytes() { return captureBytes; }

    /** Object count per class, biggest first. Works for full mementos and for the recorder's newest one. */
    public List<Map.Entry<String, Integer>> histogram() {
        final Map<String, Integer> h = new HashMap<>();
        if (owner == null) {
            for (Object t : targets) { h.merge(t.getClass().getName(), 1, Integer::sum); }
        } else if (owner.last == this) {
            for (Node x : owner.registry.values()) { h.merge(x.obj.getClass().getName(), 1, Integer::sum); }
        }
        final List<Map.Entry<String, Integer>> out = new ArrayList<>(h.entrySet());
        out.sort((a, b) -> b.getValue() - a.getValue());
        return out;
    }

    /** How many of this memento's snapshots are the very same instances as in another one (full form, tests). */
    int sharedWith(GameMemento other) {
        final int n = Math.min(snaps.length, other.snaps.length);
        int shared = 0;
        for (int i = 0; i < n; i++) { if (snaps[i] == other.snaps[i]) { shared++; } }
        return shared;
    }

    /**
     * Puts the game back as it was when this memento was captured. Returns false, having touched nothing, when this
     * memento is no longer restorable (it was trimmed, rewound past, or its recorder was reset); true otherwise
     * (check {@link #problems} for fields or containers that could not be written).
     */
    public boolean restore() {
        if (owner != null) {
            if (owner.restoreTo(this)) { return true; }
            problems.add("memento is no longer part of the recorder's history");
            return false;
        }
        // Fields first (so hash codes are right again), then container contents.
        if (nObjs >= 0) {
            for (int i = 0; i < nObjs; i++) {
                writeFields(targets[i], (ObjSnap) snaps[i]);
            }
            for (int i = nObjs; i < targets.length; i++) {
                if (snaps[i] != EMPTY_SEQUENCE || !knownEmpty(targets[i])) {
                    restoreContainer(targets[i], snaps[i], targetKinds[i]);
                }
            }
        } else {
            for (int i = 0; i < targets.length; i++) {
                if (snaps[i] instanceof ObjSnap s) { writeFields(targets[i], s); }
            }
            for (int i = 0; i < targets.length; i++) {
                if (!(snaps[i] instanceof ObjSnap)) {
                    final Kind k = targetKinds != null ? targetKinds[i] : kindOf(targets[i].getClass());
                    restoreContainer(targets[i], snaps[i], k);
                }
            }
        }
        return true;
    }

    private void writeFields(Object o, ObjSnap s) {
        if (o instanceof Card card) card.forgetReplacementMisses();
        final ClassInfo ci = s.ci;
        if (ci.check != null && ci.check.matches(o, s.refs, s.prims)) { return; }
        if (ci.variableLayout && ((SpellAbilityVariables) o).matchesUndoFields(s.refs, s.prims)) { return; }
        final Object[] refs = s.refs;
        final VarHandle[] rvh = ci.storedRefVh;
        final Field[] rfs = ci.storedRefFields;
        for (int i = 0; i < refs.length; i++) {
            final Object want = refs[i];
            final VarHandle vh = rvh[i];
            if (vh != null) {
                if (vh.get(o) != want) { vh.set(o, want); }
            } else {
                try {
                    if (rfs[i].get(o) != want) { rfs[i].set(o, want); }
                } catch (Exception ex) {
                    problems.add("write " + rfs[i]);
                }
            }
        }
        final long[] prims = s.prims;
        final VarHandle[] pvh = ci.storedPrimVh;
        final Field[] pfs = ci.storedPrimFields;
        final int[] pks = ci.storedPrimKind;
        for (int i = 0; i < prims.length; i++) {
            final long want = prims[i];
            final VarHandle vh = pvh[i];
            final int pk = pks[i];
            if (vh != null) {
                switch (pk) {
                    case P_INT: { final int w = (int) want; if ((int) vh.get(o) != w) { vh.set(o, w); } break; }
                    case P_LONG: { if ((long) vh.get(o) != want) { vh.set(o, want); } break; }
                    case P_BOOL: { final boolean w = want != 0L; if ((boolean) vh.get(o) != w) { vh.set(o, w); } break; }
                    case P_DOUBLE: { if (Double.doubleToRawLongBits((double) vh.get(o)) != want) { vh.set(o, Double.longBitsToDouble(want)); } break; }
                    case P_FLOAT: { if (Float.floatToRawIntBits((float) vh.get(o)) != (int) want) { vh.set(o, Float.intBitsToFloat((int) want)); } break; }
                    case P_BYTE: { final byte w = (byte) want; if ((byte) vh.get(o) != w) { vh.set(o, w); } break; }
                    case P_SHORT: { final short w = (short) want; if ((short) vh.get(o) != w) { vh.set(o, w); } break; }
                    default: { final char w = (char) want; if ((char) vh.get(o) != w) { vh.set(o, w); } break; }
                }
            } else {
                try {
                    if (readPrim(pfs[i], pk, o) != want) { writePrim(pfs[i], pk, o, want); }
                } catch (Exception ex) {
                    problems.add("write " + pfs[i]);
                }
            }
        }
    }

    // Most containers on an AI branch are still empty. Use exact classes
    // to preserve iterator behaviour (including errors) on custom collections.
    private static boolean knownEmpty(Object target) {
        Class<?> type = target.getClass();
        if (type == HashMap.class) { return ((HashMap<?, ?>) target).isEmpty(); }
        if (type == ArrayList.class) { return ((ArrayList<?>) target).isEmpty(); }
        if (type == forge.util.collect.FSnapshotTable.class) {
            return ((forge.util.collect.FSnapshotTable<?, ?, ?>) target).isEmpty();
        }
        if (target instanceof EnumSet<?> flags) return flags.isEmpty();
        if (type == forge.util.collect.FCollection.class || type == forge.game.card.CardCollection.class
                || type == forge.game.player.PlayerCollection.class
                || type == forge.trackable.TrackableCollection.class) {
            return ((forge.util.collect.FCollection<?>) target).isEmpty();
        }
        if (type == TreeMap.class) { return ((TreeMap<?, ?>) target).isEmpty(); }
        if (type == EnumMap.class) { return ((EnumMap<?, ?>) target).isEmpty(); }
        // Avoid materializing the backing EnumMap when capturing a fresh ability.
        if (target instanceof forge.game.spellability.SpellAbility.AbilityObjects p) { return p.isEmpty(); }
        if (target instanceof forge.game.spellability.SpellAbility.KeywordAmounts p) { return p.isEmpty(); }
        if (target instanceof forge.game.spellability.SpellAbility.PaidLists p) { return p.isEmpty(); }
        if (type == HashSet.class || type == LinkedHashSet.class) { return ((HashSet<?>) target).isEmpty(); }
        if (type == BUILT_LIST_MULTIMAP) { return ((Multimap<?, ?>) target).isEmpty(); }
        if (type == forge.game.spellability.TargetChoices.class) {
            return ((forge.game.spellability.TargetChoices) target).isEmpty();
        }
        if (type == com.google.common.collect.HashMultiset.class) {
            return ((com.google.common.collect.HashMultiset<?>) target).size() == 0;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private void restoreContainer(Object c, Snap snap, Kind kind) {
        try {
            switch (kind) {
                case ARRAY:
                    if (snap instanceof PrimArrSnap p) {
                        if (!samePrimArray(c, p.copy)) {
                            System.arraycopy(p.copy, 0, c, 0, Array.getLength(p.copy));
                        }
                    } else {
                        final Object[] items = ((SeqSnap) snap).items;
                        if (!sameItems((Object[]) c, items, items.length)) {
                            System.arraycopy(items, 0, c, 0, items.length);
                        }
                    }
                    break;
                case MAP: {
                    if (c instanceof SpellProperties properties) {
                        c = properties.expand();
                    }
                    final Map<Object, Object> m = (Map<Object, Object>) c;
                    final Object[] kv = ((SeqSnap) snap).items;
                    if (c instanceof PropertyMap p && p.saved == snap) { break; }
                    if (sameMap(m, kv)) { break; }
                    m.clear();
                    for (int i = 0; i < kv.length; i += 2) { m.put(kv[i], kv[i + 1]); }
                    break;
                }
                case MULTIMAP: {
                    final Multimap<Object, Object> m = (Multimap<Object, Object>) c;
                    final Object[] kv = ((SeqSnap) snap).items;
                    if (sameMultimap(m, kv)) { break; }
                    m.clear();
                    for (int i = 0; i < kv.length; i += 2) { m.put(kv[i], kv[i + 1]); }
                    break;
                }
                case TABLE: {
                    final Table<Object, Object, Object> t = (Table<Object, Object, Object>) c;
                    final Object[] rcv = ((SeqSnap) snap).items;
                    if (sameTable(t, rcv)) { break; }
                    t.clear();
                    for (int i = 0; i < rcv.length; i += 3) { t.put(rcv[i], rcv[i + 1], rcv[i + 2]); }
                    break;
                }
                case COLLECTION: {
                    final Collection<Object> col = (Collection<Object>) c;
                    final Object[] items = ((SeqSnap) snap).items;
                    if (sameElements(col, items)) { break; }
                    col.clear();
                    Collections.addAll(col, items);
                    break;
                }
                default:
                    break;
            }
        } catch (RuntimeException ex) {
            problems.add("container " + c.getClass().getName() + ": " + ex);
        }
    }

    private static boolean sameElements(Collection<?> col, Object[] arr) {
        final int n = arr.length;
        if (col.size() != n) { return false; }
        if (n == 0) { return true; }
        if (col instanceof RandomAccess && col instanceof List<?> list) {
            for (int i = 0; i < n; i++) { if (list.get(i) != arr[i]) { return false; } }
            return true;
        }
        int i = 0;
        for (Object x : col) { if (x != arr[i++]) { return false; } }
        return true;
    }

    private static boolean sameMap(Map<?, ?> m, Object[] kv) {
        if (m.size() * 2 != kv.length) { return false; }
        if (kv.length == 0) { return true; }
        // Enum keys are singletons and iteration always follows declaration order.
        // With equal sizes a point lookup per saved entry proves the same sequence.
        // Subclasses and maps with insertion order still need the general check.
        if (m.getClass() == EnumMap.class || m instanceof PropertyMap) {
            for (int i = 0; i < kv.length; i += 2) {
                final Object key = kv[i], value = kv[i + 1];
                if (m.get(key) != value || (value == null && !m.containsKey(key))) { return false; }
            }
            return true;
        }
        int i = 0;
        for (Map.Entry<?, ?> e : m.entrySet()) {
            if (e.getKey() != kv[i] || e.getValue() != kv[i + 1]) { return false; }
            i += 2;
        }
        return true;
    }

    private static boolean sameMultimap(Multimap<?, ?> m, Object[] kv) {
        if (m.size() * 2 != kv.length) { return false; }
        if (kv.length == 0) { return true; }
        int i = 0;
        for (Map.Entry<?, ?> e : m.entries()) {
            if (e.getKey() != kv[i] || e.getValue() != kv[i + 1]) { return false; }
            i += 2;
        }
        return true;
    }

    private static boolean sameTable(Table<?, ?, ?> t, Object[] rcv) {
        if (t.size() * 3 != rcv.length) { return false; }
        if (rcv.length == 0) { return true; }
        int i = 0;
        for (Table.Cell<?, ?, ?> cell : t.cellSet()) {
            if (cell.getRowKey() != rcv[i] || cell.getColumnKey() != rcv[i + 1] || cell.getValue() != rcv[i + 2]) { return false; }
            i += 3;
        }
        return true;
    }

    /** Content equality of two primitive arrays of the same type (no allocation). */
    private static boolean samePrimArray(Object a, Object b) {
        if (a == b) { return true; }
        if (a instanceof int[] x && b instanceof int[] y) { return Arrays.equals(x, y); }
        if (a instanceof long[] x && b instanceof long[] y) { return Arrays.equals(x, y); }
        if (a instanceof boolean[] x && b instanceof boolean[] y) { return Arrays.equals(x, y); }
        if (a instanceof double[] x && b instanceof double[] y) { return Arrays.equals(x, y); }
        if (a instanceof float[] x && b instanceof float[] y) { return Arrays.equals(x, y); }
        if (a instanceof byte[] x && b instanceof byte[] y) { return Arrays.equals(x, y); }
        if (a instanceof short[] x && b instanceof short[] y) { return Arrays.equals(x, y); }
        if (a instanceof char[] x && b instanceof char[] y) { return Arrays.equals(x, y); }
        return false;
    }

    private static boolean sameItems(Object[] stored, Object[] scratch, int n) {
        if (stored.length != n) { return false; }
        for (int i = 0; i < n; i++) { if (stored[i] != scratch[i]) { return false; } }
        return true;
    }

    // test oracle

    /** Field-level differences between two full mementos (debugging / tests). Empty = same state. */
    public List<String> diff(GameMemento other) {
        if (owner != null || other.owner != null) {
            return Collections.singletonList("diff needs full mementos (GameMemento.capture)");
        }
        final IdentityHashMap<Object, Snap> theirs = new IdentityHashMap<>(other.targets.length * 2 + 1);
        for (int i = 0; i < other.targets.length; i++) { theirs.put(other.targets[i], other.snaps[i]); }
        final List<String> out = new ArrayList<>();
        for (int i = 0; i < targets.length; i++) {
            final Snap a = snaps[i], b = theirs.get(targets[i]);
            final String n = targets[i].getClass().getSimpleName();
            if (b == null) { out.add("unreachable: " + n); continue; }
            if (a == b) { continue; }
            if (a instanceof ObjSnap x && b instanceof ObjSnap y && x.ci == y.ci) {
                int ri = 0, pi = 0;
                for (int f = 0; f < x.ci.fields.length; f++) {
                    if (!x.ci.stored[f]) { continue; }
                    final boolean same = x.ci.pk[f] == P_REF ? x.refs[ri++] == y.refs[ri - 1]
                            : x.prims[pi++] == y.prims[pi - 1];
                    if (!same) { out.add(n + "." + x.ci.fields[f].getName()); }
                }
            } else if (a instanceof SeqSnap x && b instanceof SeqSnap y) {
                if (!sameItems(x.items, y.items, y.items.length)) { out.add("container " + n); }
            } else if (a instanceof PrimArrSnap x && b instanceof PrimArrSnap y) {
                if (!samePrimArray(x.copy, y.copy)) { out.add("primitive array " + n); }
            } else {
                out.add("changed kind: " + n);
            }
        }
        return out;
    }

    // classification (cached per class)

    private static Kind kindOf(Class<?> c) {
        Kind k = KINDS.get(c);
        if (k == null) { k = computeKind(c); KINDS.put(c, k); }
        return k;
    }

    private static Kind computeKind(Class<?> c) {
        if (Enum.class.isAssignableFrom(c) || CharSequence.class.isAssignableFrom(c)
                || Number.class.isAssignableFrom(c) || c == Boolean.class || c == Character.class || c == Class.class) {
            return Kind.LEAF;
        }
        if (c.isArray()) { return Kind.ARRAY; }
        final String n = c.getName();
        final boolean isMap = Map.class.isAssignableFrom(c), isMulti = Multimap.class.isAssignableFrom(c),
                isTable = Table.class.isAssignableFrom(c), isCol = Collection.class.isAssignableFrom(c);
        if (c == BUILT_LIST_MULTIMAP) { return Kind.MULTIMAP; }
        if (isMap || isMulti || isTable || isCol) {
            if (n.contains("Immutable") || n.contains("Unmodifiable")) { return Kind.LEAF; }
            // JDK/Guava view classes (keySet(), subList(), ...) would write through to their backing store
            if ((n.startsWith("java.util.") || n.startsWith("com.google.common.")) && n.contains("$")
                    && !n.contains("Synchronized")) {
                return Kind.LEAF;
            }
            if (isMap) { return Kind.MAP; }
            if (isMulti) { return Kind.MULTIMAP; }
            if (isTable) { return Kind.TABLE; }
            return Kind.COLLECTION;
        }
        if (c.isAnonymousClass() || c.isSynthetic() || n.contains("$$")) { return Kind.LEAF; } // closures
        for (String s : SKIP) { if (n.startsWith(s)) { return Kind.LEAF; } }
        for (String p : WALK) { if (n.startsWith(p)) { return Kind.OBJECT; } }
        return Kind.LEAF;
    }

    private static ClassInfo infoOf(Class<?> c) {
        ClassInfo ci = INFOS.get(c);
        if (ci == null) { ci = new ClassInfo(c); INFOS.put(c, ci); }
        return ci;
    }

    private static int primKind(Class<?> t) {
        if (!t.isPrimitive()) { return P_REF; }
        if (t == int.class) { return P_INT; }
        if (t == long.class) { return P_LONG; }
        if (t == boolean.class) { return P_BOOL; }
        if (t == double.class) { return P_DOUBLE; }
        if (t == float.class) { return P_FLOAT; }
        if (t == byte.class) { return P_BYTE; }
        if (t == short.class) { return P_SHORT; }
        return P_CHAR;
    }

    private static long readPrim(Field f, int kind, Object o) throws IllegalAccessException {
        switch (kind) {
            case P_INT: return f.getInt(o);
            case P_LONG: return f.getLong(o);
            case P_BOOL: return f.getBoolean(o) ? 1L : 0L;
            case P_DOUBLE: return Double.doubleToRawLongBits(f.getDouble(o));
            case P_FLOAT: return Float.floatToRawIntBits(f.getFloat(o));
            case P_BYTE: return f.getByte(o);
            case P_SHORT: return f.getShort(o);
            default: return f.getChar(o);
        }
    }

    private static void writePrim(Field f, int kind, Object o, long v) throws IllegalAccessException {
        switch (kind) {
            case P_INT: f.setInt(o, (int) v); break;
            case P_LONG: f.setLong(o, v); break;
            case P_BOOL: f.setBoolean(o, v != 0L); break;
            case P_DOUBLE: f.setDouble(o, Double.longBitsToDouble(v)); break;
            case P_FLOAT: f.setFloat(o, Float.intBitsToFloat((int) v)); break;
            case P_BYTE: f.setByte(o, (byte) v); break;
            case P_SHORT: f.setShort(o, (short) v); break;
            default: f.setChar(o, (char) v); break;
        }
    }

    // capturing

    /**
     * Owns the "latest snapshot per object" registry and the chain of reverse deltas behind it.
     * Keep one per game (UndoManager does). Game thread only.
     *
     * Invariant: the registry always describes exactly the state of {@link #last}. Capturing a new memento moves the
     * registry forward and stores, in the previous memento, how to move it back; restoring moves it back.
     */
    public static final class Recorder {
        private IdentityHashMap<Object, Node> registry = new IdentityHashMap<>();
        // Only the thread-local one-shot recorder needs this queue. History
        // recorders keep their Node registry and differential capture semantics.
        // Standalone capture only needs membership. Use one reference per
        // slot and keep the table at most half full. The live queue holds
        // each inserted identity exactly once, including during a resize.
        private Object[] seen;
        private Object[] queue;
        private Kind[] kinds;
        private Snap[] saved;
        // The same nodes as in the registry, in dense arrays: restoring and sweeping walk these sequentially instead
        // of iterating the hash table. Order is not meaningful (removal swaps the last node into the hole).
        private Node[] objs = new Node[INITIAL_SCRATCH];
        private Node[] conts = new Node[INITIAL_SCRATCH];
        private int no, nc;
        private Node[] work = new Node[INITIAL_SCRATCH];   // breadth-first work list of the capture in progress
        private int wn;
        private Node[] dn = new Node[INITIAL_SCRATCH];     // reverse delta being built
        private HistoryData[] ds = new HistoryData[INITIAL_SCRATCH];
        private int dc;
        private long deltaBytes;
        private Object[] sRefs = new Object[256];
        private long[] sPrims = new long[64];
        private int sn;          // used part of sRefs for sequences
        private int highWater;   // for clearing sRefs after a capture
        private int gen;
        private GameMemento current;   // the memento being built (receives read problems)
        private GameMemento last;      // newest memento of the chain; the registry describes its state
        private boolean recording;     // true while a reverse delta is being collected
        private long liveBytes;        // estimated heap of the registry: nodes plus current snapshots
        /** Conservative, decaying estimate of incremental capture allocation. */
        private long lastCaptureBytes;
        /** Allocation estimate for refreshing a detached baseline without storing reverse deltas. */
        private long lastRebaseCaptureBytes;
        /** Measured cost of the last initial / standalone full-graph capture; survives reset. */
        private long lastFullCaptureBytes;

        /** Debug only (off by default): list fields holding values the walker treats as opaque. */
        public boolean debugBlindSpots;
        public final Set<String> blindSpots = new TreeSet<>();
        private final Set<Field> blindSeen = Collections.newSetFromMap(new IdentityHashMap<>());

        /** Stats of the last capture, handy for logging how well sharing works. */
        public int lastAllocated, lastReused;
        /** Size of the reverse delta the last capture attached to the memento before it. */
        private int lastDeltaEntries;
        private long lastDeltaBytes;
        int registrySize() { return registry.size(); }   // tests

        /** Estimated heap held by the recorder itself: one node and one snapshot per tracked object. */
        public long liveBytes() { return liveBytes; }

        /** Estimated allocation of a recent incremental capture, excluding the initial full graph. */
        public long lastCaptureBytes() { return lastCaptureBytes; }

        /** Estimated allocation of the initial full-graph capture, retained across reset for safe rebuilding. */
        public long lastFullCaptureBytes() { return lastFullCaptureBytes; }

        /** Estimated allocation of a baseline refresh after history has been detached. */
        public long lastRebaseCaptureBytes() { return lastRebaseCaptureBytes; }

        /** True when a registry exists but the next capture must establish a fresh baseline. */
        public boolean needsBaseline() { return last == null; }

        /** Entries in / estimated heap of the delta the last capture produced (predicts the next one). */
        public int lastDeltaEntries() { return lastDeltaEntries; }
        public long lastDeltaBytes() { return lastDeltaBytes; }
        /** True if {@code m} is the newest memento, i.e. the state the recorder currently describes. */
        public boolean isLatest(GameMemento m) { return m != null && m == last && m.owner == this; }

        /** Tests: the dense arrays must hold exactly the registry's nodes, each at the index it records. */
        boolean checkDense() {
            if (no + nc != registry.size()) { return false; }
            for (int i = 0; i < no; i++) {
                final Node n = objs[i];
                if (n == null || !n.isObj || n.idx != i || registry.get(n.obj) != n) { return false; }
            }
            for (int i = 0; i < nc; i++) {
                final Node n = conts[i];
                if (n == null || n.isObj || n.idx != i || registry.get(n.obj) != n) { return false; }
            }
            for (int i = no; i < objs.length; i++) { if (objs[i] != null) { return false; } }
            for (int i = nc; i < conts.length; i++) { if (conts[i] != null) { return false; } }
            return true;
        }

        private void link(final Node n) {
            if (n.isObj) {
                if (no == objs.length) { objs = Arrays.copyOf(objs, no * 2); }
                n.idx = no;
                objs[no++] = n;
            } else {
                if (nc == conts.length) { conts = Arrays.copyOf(conts, nc * 2); }
                n.idx = nc;
                conts[nc++] = n;
            }
        }

        private void unlink(final Node n) {
            final Node[] a = n.isObj ? objs : conts;
            final int last = n.isObj ? --no : --nc;
            final Node l = a[last];
            a[last] = null;
            if (l != n) { a[n.idx] = l; l.idx = n.idx; }
        }

        /** Recomputes {@link #liveBytes()} from scratch (tests: the incremental figure must always equal this). */
        long recomputeLiveBytes() {
            long n = 0;
            for (Node x : registry.values()) { n += NODE_BYTES + x.snap.bytes(); }
            return n;
        }

        /**
         * Forgets the chain but keeps the registry, so the next capture still shares unchanged snapshots. Use when
         * the history was dropped (the next memento starts a new chain and no delta is wasted on the old one).
         */
        public void detach() { last = null; }

        /** Forgets everything and gives the memory back; mementos taken so far can no longer be restored. */
        public void reset() {
            registry = new IdentityHashMap<>();   // clear() would keep the big table
            objs = new Node[INITIAL_SCRATCH];
            conts = new Node[INITIAL_SCRATCH];
            no = 0;
            nc = 0;
            work = new Node[INITIAL_SCRATCH];
            wn = 0;
            dn = new Node[INITIAL_SCRATCH];
            ds = new HistoryData[INITIAL_SCRATCH];
            dc = 0;
            deltaBytes = 0;
            sRefs = new Object[256];
            sPrims = new long[64];
            sn = 0;
            highWater = 0;
            liveBytes = 0;
            lastDeltaEntries = 0;
            lastDeltaBytes = 0;
            last = null;
            current = null;
            recording = false;
        }

        /** Captures the graph below {@code root} as the next memento of this recorder's history. */
        public GameMemento capture(Object root) { return run(root, true); }

        /** Captures a self-contained memento (full form) that does not depend on this recorder afterwards. */
        public GameMemento captureStandalone(Object root) { return run(root, false); }

        private GameMemento run(final Object root, final boolean chained) {
            final boolean hadRegistry = !registry.isEmpty();
            final long scratchBefore = scratchBytes();
            final int g = ++gen;
            final GameMemento m = new GameMemento();
            current = m;
            lastAllocated = 0;
            lastReused = 0;
            lastDeltaEntries = 0;
            lastDeltaBytes = 0;
            final GameMemento prev = chained ? last : null;
            recording = prev != null;
            dc = 0;
            deltaBytes = 0;
            wn = 0;
            long allocatedBytes = 0L;
            long deltaAllocatedBytes = 0L;
            try {
                enqueue(root);
                for (int wi = 0; wi < wn; wi++) {
                    final Node n = work[wi];
                    final Snap old = n.snap;
                    final Snap now = snapshot(n.obj, n.kind, old);
                    if (now != old) {
                        n.snap = now;
                        liveBytes += old == null ? NODE_BYTES + now.bytes() : now.bytes() - old.bytes();
                        allocatedBytes += now.bytes() + (old == null ? NODE_BYTES : 0L);
                        if (recording) { deltaAllocatedBytes += note(n, old, now); }
                    }
                }
                // Objects no longer reachable: remember them so a rewind can bring them back. Walking downwards means
                // the node swapped into a hole by unlink() has already been checked.
                for (int i = no - 1; i >= 0; i--) { if (objs[i].gen != g) { forget(objs[i]); } }
                for (int i = nc - 1; i >= 0; i--) { if (conts[i].gen != g) { forget(conts[i]); } }
                if (chained) {
                    final Node[] undoN = dc == 0 ? NO_NODES : Arrays.copyOf(dn, dc);
                    final HistoryData[] undoD = dc == 0 ? NO_DELTAS : Arrays.copyOf(ds, dc);
                    m.owner = this;
                    m.size = wn;
                    if (prev != null) {
                        prev.undoNodes = undoN;
                        prev.undoDeltas = undoD;
                        prev.undoBytes = deltaBytes;
                        prev.next = m;
                    }
                    last = m;
                    lastDeltaEntries = dc;
                    lastDeltaBytes = deltaBytes;
                    final long arrays = dc == 0 ? 0L : 32L + 16L * dc;
                    final long captureBytes = allocatedBytes + deltaAllocatedBytes
                            + Math.max(0L, scratchBytes() - scratchBefore)
                            + MEMENTO_BYTES + arrays;
                    m.captureBytes = captureBytes;
                    if (hadRegistry) {
                        if (recording) {
                            // Keep a conservative recent high-water mark; decay slowly after quieter actions.
                            final long decayed = lastCaptureBytes - lastCaptureBytes / 8L;
                            lastCaptureBytes = Math.max(captureBytes, decayed);
                        } else {
                            // A detached recorder refreshes its baseline without retaining reverse deltas.
                            final long decayed = lastRebaseCaptureBytes - lastRebaseCaptureBytes / 8L;
                            lastRebaseCaptureBytes = Math.max(captureBytes, decayed);
                            // A successful baseline-only capture is evidence that recent work is
                            // cheaper than the previous delta high-water mark. Lower that mark
                            // gradually so low-memory devices can resume recording small edits.
                            lastCaptureBytes = Math.max(captureBytes * 2L, lastCaptureBytes / 2L);
                        }
                    } else {
                        lastFullCaptureBytes = captureBytes;
                        lastCaptureBytes = 0L;
                        lastRebaseCaptureBytes = 0L;
                    }
                } else {
                    m.targets = new Object[wn];
                    m.snaps = new Snap[wn];
                    m.targetKinds = new Kind[wn];
                    int oi = 0, ci = wn;
                    for (int i = 0; i < wn; i++) {
                        final Node nd = work[i];
                        if (nd.snap instanceof ObjSnap) {
                            m.targets[oi] = nd.obj;
                            m.snaps[oi] = nd.snap;
                            m.targetKinds[oi] = nd.kind;
                            oi++;
                        } else {
                            ci--;
                            m.targets[ci] = nd.obj;
                            m.snaps[ci] = nd.snap;
                            m.targetKinds[ci] = nd.kind;
                        }
                    }
                    m.nObjs = oi;
                    // Standalone snapshots (notably AI rollback marks) also report their allocation
                    // estimate. They use a separate Recorder from human undo history.
                    m.captureBytes = allocatedBytes + Math.max(0L, scratchBytes() - scratchBefore)
                            + MEMENTO_BYTES + 32L + 16L * wn;
                }
            } catch (final RuntimeException | Error e) {
                reset();   // never leave a half-updated registry or a dangling chain behind
                throw e;
            } finally {
                releaseScratch();
            }
            return m;
        }

        private void forget(final Node x) {
            liveBytes -= NODE_BYTES + x.snap.bytes();
            if (recording) { note(x, x.snap, null); }
            registry.remove(x.obj);
            unlink(x);
        }

        /** Don't pin game objects through scratch buffers, and don't keep oversized ones. */
        /** Approximate retained capacities of recorder scratch arrays, for the next-capture safety estimate. */
        private long scratchBytes() {
            return arr(work.length) + arr(objs.length) + arr(conts.length) + arr(dn.length)
                    + arr(ds.length) + arr(sRefs.length) + arr(sPrims.length);
        }

        // No registry, reverse deltas, or reachability sweep for a fresh AI mark.
        // Keep BFS traversal and the exact field-first, reverse-container restore order.
        private GameMemento captureFresh(final Object root) {
            // An iterator can call capture recursively. It must not overwrite
            // the outer traversal or the state it will eventually return.
            if (current != null) { return new Recorder().captureStandalone(root); }
            if (seen == null) {
                queue = new Object[INITIAL_SCRATCH];
                kinds = new Kind[INITIAL_SCRATCH];
                saved = new Snap[INITIAL_SCRATCH];
                seen = new Object[2 * INITIAL_SCRATCH];
            }
            final GameMemento m = new GameMemento();
            current = m;
            lastAllocated = lastReused = 0;
            final long before = scratchBytes() + 3L * arr(queue.length);
            long bytes = 0;
            try {
                enqueue(root);
                for (int i = 0; i < wn; i++) {
                    final Snap s = snapshot(queue[i], kinds[i], null);
                    saved[i] = s;
                    bytes += NODE_BYTES + s.bytes(); // keep the conservative node allowance
                }
                m.targets = new Object[wn];
                m.snaps = new Snap[wn];
                m.targetKinds = new Kind[wn];
                int lo = 0, hi = wn;
                for (int i = 0; i < wn; i++) {
                    final int dst = kinds[i] == Kind.OBJECT ? lo++ : --hi;
                    m.targets[dst] = queue[i];
                    m.snaps[dst] = saved[i];
                    m.targetKinds[dst] = kinds[i];
                }
                m.nObjs = lo;
                m.captureBytes = bytes + Math.max(0L, scratchBytes() + 3L * arr(queue.length) - before)
                        + MEMENTO_BYTES + 32L + 16L * wn;
                return m;
            } finally {
                // Four 100-card decks typically visit 110k to 130k objects.
                // Bound storage to one ordinary board per game thread.
                if (queue.length > 2 * MAX_KEPT_SCRATCH) {
                    queue = null;
                    saved = null;
                    kinds = null;
                    seen = null;
                } else {
                    Arrays.fill(seen, null);
                    Arrays.fill(queue, 0, wn, null);
                    Arrays.fill(saved, 0, wn, null);
                }
                wn = 0;
                // An iterator can throw before snapSequence records its high-water mark.
                highWater = sRefs.length;
                releaseScratch();
            }
        }

        private void releaseScratch() {
            if (work.length > MAX_KEPT_SCRATCH) { work = new Node[INITIAL_SCRATCH]; }
            else { Arrays.fill(work, 0, Math.min(wn, work.length), null); }
            wn = 0;
            if (dn.length > MAX_KEPT_SCRATCH) { dn = new Node[INITIAL_SCRATCH]; ds = new HistoryData[INITIAL_SCRATCH]; }
            else {
                Arrays.fill(dn, 0, Math.min(dc, dn.length), null);
                Arrays.fill(ds, 0, Math.min(dc, ds.length), null);
            }
            dc = 0;
            if (sRefs.length > MAX_KEPT_SCRATCH) { sRefs = new Object[256]; }
            else { Arrays.fill(sRefs, 0, Math.min(highWater, sRefs.length), null); }
            highWater = 0;
            current = null;
            recording = false;
        }

        private long note(final Node n, final Snap old, final Snap now) {
            if (dc == dn.length) {
                dn = Arrays.copyOf(dn, dc * 2);
                ds = Arrays.copyOf(ds, dc * 2);
            }
            // Keep a full snapshot directly when a compact patch is not worthwhile. This avoids
            // allocating a wrapper object around every fallback snapshot.
            final HistoryData delta = old == null ? null
                    : now == null ? old : UndoDelta.between(old, now);
            dn[dc] = n;
            ds[dc] = delta;
            dc++;
            deltaBytes += ENTRY_BYTES + (delta == null ? 0L : delta.bytes());
            return delta instanceof UndoDelta ? delta.bytes() : 0L;
        }

        // restoring

        /**
         * Puts the live objects back to the state of {@code m} and makes {@code m} the newest memento (everything
         * captured after it is dropped). Returns false, touching nothing, if {@code m} is not the newest memento or
         * an older one still linked to it.
         */
        public boolean restoreTo(final GameMemento m) {
            if (m == null || m.owner != this || last == null) { return false; }
            int steps = 0;
            for (GameMemento x = m; x != last; x = x.next) {
                if (x == null) { return false; }
                steps++;
            }
            if (steps > 0) {
                final GameMemento[] chain = new GameMemento[steps];
                GameMemento x = m;
                for (int i = 0; i < steps; i++) { chain[i] = x; x = x.next; }
                try {
                    for (int i = steps - 1; i >= 0; i--) { rewind(chain[i]); }   // newest step first
                } catch (final RuntimeException | OutOfMemoryError e) {
                    reset();
                    m.problems.add("rewind failed: " + e);
                    return false;
                }
                for (final GameMemento c : chain) {
                    c.next = null;
                    c.undoNodes = NO_NODES;
                    c.undoDeltas = NO_DELTAS;
                    c.undoBytes = 0;
                }
            }
            last = m;
            // Fields first (so hash codes are right again), then container contents.
            for (int i = 0; i < no; i++) {
                final Node nd = objs[i];
                if (nd.snap instanceof ObjSnap s) { m.writeFields(nd.obj, s); }
            }
            for (int i = 0; i < nc; i++) {
                final Node nd = conts[i];
                m.restoreContainer(nd.obj, nd.snap, nd.kind);
            }
            return true;
        }

        /** Moves the registry from the state after {@code c} back to the state of {@code c}. */
        private void rewind(final GameMemento c) {
            final Node[] ns = c.undoNodes;
            final HistoryData[] deltas = c.undoDeltas;
            for (int i = 0; i < ns.length; i++) {
                final Node nd = ns[i];
                final HistoryData delta = deltas[i];
                final boolean present = registry.get(nd.obj) == nd;
                if (delta == null) {               // appeared after c: forget it
                    if (present) {
                        registry.remove(nd.obj);
                        unlink(nd);
                        liveBytes -= NODE_BYTES + nd.snap.bytes();
                    }
                } else if (present) {              // changed after c: restore a patch or use the old full snapshot
                    final Snap old = delta instanceof UndoDelta patch ? patch.restore(nd.snap) : (Snap) delta;
                    liveBytes += old.bytes() - nd.snap.bytes();
                    nd.snap = old;
                } else {                           // disappeared after c: bring back its full old snapshot
                    if (!(delta instanceof Snap old)) {
                        throw new IllegalStateException("missing object has no full reverse snapshot");
                    }
                    nd.snap = old;
                    registry.put(nd.obj, nd);
                    link(nd);
                    liveBytes += NODE_BYTES + old.bytes();
                }
            }
        }

        // snapshotting

        private static boolean addIdentity(Object[] table, Object v) {
            final int mask = table.length - 1;
            int slot = System.identityHashCode(v) & mask;
            while (table[slot] != null) {
                if (table[slot] == v) { return false; }
                slot = (slot + 1) & mask;
            }
            table[slot] = v;
            return true;
        }

        private void growQueue() {
            final int length = Math.multiplyExact(wn, 2);
            final Object[] larger = new Object[Math.multiplyExact(length, 2)];
            for (int i = 0; i < wn; ++i) { addIdentity(larger, queue[i]); }
            queue = Arrays.copyOf(queue, length);
            kinds = Arrays.copyOf(kinds, length);
            saved = Arrays.copyOf(saved, length);
            seen = larger;
        }

        private void enqueue(Object v) {
            if (v == null) { return; }
            final Kind k = kindOf(v.getClass());
            if (k == Kind.LEAF) { return; }
            if (seen != null) {
                if (!addIdentity(seen, v)) { return; }
                if (wn == queue.length) {
                    growQueue();
                    addIdentity(seen, v);
                }
                queue[wn] = v;
                kinds[wn++] = k;
                return;
            }
            Node n = registry.get(v);
            if (n == null) {
                n = new Node(v, k);
                registry.put(v, n);
                link(n);
            } else if (n.gen == gen) {
                return;
            }
            n.gen = gen;
            if (wn == work.length) { work = Arrays.copyOf(work, wn * 2); }
            work[wn++] = n;
        }

        private Snap snapshot(Object o, Kind k, Snap old) {
            if (k == Kind.OBJECT) { return snapObject(o, old); }
            if (k == Kind.ARRAY && o.getClass().getComponentType().isPrimitive()) { return snapPrimArray(o, old); }
            if (seen != null) {
                if (knownEmpty(o)) return EMPTY_SEQUENCE;
                // CardChangedWords may rebuild its cache on read. Probe only
                // during capture so refresh failures on restore still pass
                // through restoreContainer's normal error handling.
                if (o instanceof forge.game.card.CardChangedWords words && words.isEmpty()) return EMPTY_SEQUENCE;
            }
            if (o instanceof SpellProperties properties) o = properties.expand();
            if (seen != null && o instanceof PropertyMap p && !p.escaped) {
                SeqSnap snapshot = p.saved;
                if (snapshot != null) {
                    // Revisit all mutable children in original entry order.
                    if (snapshot instanceof PropertySnap properties) {
                        for (long bits = properties.children; bits != 0; bits &= bits - 1) {
                            enqueue(snapshot.items[2 * Long.numberOfTrailingZeros(bits) + 1]);
                        }
                    } else {
                        for (int i = 1; i < snapshot.items.length; i += 2) { enqueue(snapshot.items[i]); }
                    }
                    return snapshot;
                }
                snapshot = (SeqSnap) snapSequence(o, k, old);
                if (!p.escaped) { p.saved = snapshot; }
                return snapshot;
            }
            return snapSequence(o, k, old);
        }

        private void putSeq(Object x) {
            if (sn == sRefs.length) { sRefs = Arrays.copyOf(sRefs, sn * 2); }
            sRefs[sn++] = x;
            enqueue(x);
        }

        @SuppressWarnings("unchecked")
        private Snap snapSequence(Object o, Kind k, Snap old) {
            sn = 0;
            switch (k) {
                case ARRAY:
                    for (Object x : (Object[]) o) { putSeq(x); }
                    break;
                case MAP:
                    final Set<? extends Map.Entry<?, ?>> entries = o instanceof PropertyMap p
                            ? p.snapshotEntries() : ((Map<?, ?>) o).entrySet();
                    for (Map.Entry<?, ?> e : entries) { putSeq(e.getKey()); putSeq(e.getValue()); }
                    break;
                case MULTIMAP:
                    for (Map.Entry<?, ?> e : ((Multimap<?, ?>) o).entries()) { putSeq(e.getKey()); putSeq(e.getValue()); }
                    break;
                case TABLE:
                    for (Table.Cell<?, ?, ?> c : ((Table<?, ?, ?>) o).cellSet()) {
                        putSeq(c.getRowKey()); putSeq(c.getColumnKey()); putSeq(c.getValue());
                    }
                    break;
                default: // COLLECTION
                    // Subclasses can supply their own iterator, even one that throws.
                    if (o.getClass() == ArrayList.class) {
                        final ArrayList<?> list = (ArrayList<?>) o;
                        for (int i = 0, sz = list.size(); i < sz; i++) { putSeq(list.get(i)); }
                    } else {
                        for (Object x : (Collection<?>) o) { putSeq(x); }
                    }
                    break;
            }
            highWater = Math.max(highWater, sn);
            if (old instanceof SeqSnap prev && sameItems(prev.items, sRefs, sn)) {
                lastReused++;
                return prev;
            }
            lastAllocated++;
            if (sn == 0 && seen != null) { return EMPTY_SEQUENCE; }
            Object[] items = sn == 0 ? NO_OBJECTS : Arrays.copyOf(sRefs, sn);
            if (seen != null && sn <= 2 * Long.SIZE && o instanceof PropertyMap p && !p.escaped) {
                return new PropertySnap(items);
            }
            return new SeqSnap(items);
        }

        private Snap snapPrimArray(Object arr, Snap old) {
            if (old instanceof PrimArrSnap prev && samePrimArray(arr, prev.copy)) {
                lastReused++;
                return prev;
            }
            final int len = Array.getLength(arr);
            final Object copy = Array.newInstance(arr.getClass().getComponentType(), len);
            System.arraycopy(arr, 0, copy, 0, len);
            lastAllocated++;
            return new PrimArrSnap(copy);
        }

        private void enqueueFinalRefs(Object o, ClassInfo ci) {
            final VarHandle[] fvh = ci.finalRefVh;
            final Field[] ffs = ci.finalRefFields;
            for (int i = 0; i < ffs.length; i++) {
                final Object v;
                final VarHandle vh = fvh[i];
                if (vh != null) {
                    v = vh.get(o);
                } else {
                    Object tv = null;
                    try { tv = ffs[i].get(o); } catch (IllegalAccessException e) { current.problems.add("read " + ffs[i]); }
                    v = tv;
                }
                if (v != null) {
                    if (debugBlindSpots && kindOf(v.getClass()) == Kind.LEAF) { noteBlind(ffs[i], v); }
                    enqueue(v);
                }
            }
        }

        private Snap snapObject(Object o, Snap old) {
            final ClassInfo ci = infoOf(o.getClass());
            final int nRefs = ci.nRefs, nPrims = ci.nPrims;
            if (seen != null && ci.variableLayout && !debugBlindSpots) {
                SpellAbilityVariables variables = (SpellAbilityVariables) o;
                Object[] values = variables.copyUndoReferences();
                for (Object value : values) {
                    if (value != null) enqueue(value);
                }
                long[] flags = variables.matchesUndoFields(values, DEFAULT_VARIABLE_FLAGS)
                        ? DEFAULT_VARIABLE_FLAGS : variables.copyUndoFlags();
                return new ObjSnap(ci, values, flags);
            }
            // Standalone snapshots always own their fields. Fill their final
            // arrays directly instead of copying them from the history scratch.
            final Object[] refs;
            final long[] prims;
            if (seen != null) {
                refs = nRefs == 0 ? NO_OBJECTS : new Object[nRefs];
                prims = nPrims == 0 ? NO_LONGS : new long[nPrims];
            } else {
                if (sRefs.length < nRefs) { sRefs = new Object[Math.max(nRefs, sRefs.length * 2)]; }
                if (sPrims.length < nPrims) { sPrims = new long[Math.max(nPrims, sPrims.length * 2)]; }
                refs = sRefs;
                prims = sPrims;
            }

            // Only exact layouts that passed the complete rollback guard.
            // Enqueue references in the same order as the reflective reader.
            if (seen != null && ci.check != null && !debugBlindSpots
                    && (o instanceof Card || o instanceof CardState || o instanceof TrackableObject)) {
                if (o instanceof Card card) card.copyCardUndo(refs, prims);
                else if (o instanceof CardState state) state.copyCardStateUndo(refs, prims);
                else ((TrackableObject) o).copyViewUndo(refs, prims);
                for (Object value : refs) {
                    if (value != null) enqueue(value);
                }
                enqueueFinalRefs(o, ci);
                return new ObjSnap(ci, refs, prims);
            }

            final VarHandle[] rvh = ci.storedRefVh;
            final Field[] rfs = ci.storedRefFields;
            for (int i = 0; i < nRefs; i++) {
                final Object v;
                final VarHandle vh = rvh[i];
                if (vh != null) {
                    v = vh.get(o);
                } else {
                    Object tv = null;
                    try { tv = rfs[i].get(o); } catch (IllegalAccessException e) { current.problems.add("read " + rfs[i]); }
                    v = tv;
                }
                refs[i] = v;
                if (v != null) {
                    if (debugBlindSpots && kindOf(v.getClass()) == Kind.LEAF) { noteBlind(rfs[i], v); }
                    enqueue(v);
                }
            }
            enqueueFinalRefs(o, ci);
            final VarHandle[] pvh = ci.storedPrimVh;
            final Field[] pfs = ci.storedPrimFields;
            final int[] pks = ci.storedPrimKind;
            for (int i = 0; i < nPrims; i++) {
                final VarHandle vh = pvh[i];
                final int pk = pks[i];
                if (vh != null) {
                    switch (pk) {
                        case P_INT: prims[i] = (int) vh.get(o); break;
                        case P_LONG: prims[i] = (long) vh.get(o); break;
                        case P_BOOL: prims[i] = ((boolean) vh.get(o)) ? 1L : 0L; break;
                        case P_DOUBLE: prims[i] = Double.doubleToRawLongBits((double) vh.get(o)); break;
                        case P_FLOAT: prims[i] = Float.floatToRawIntBits((float) vh.get(o)); break;
                        case P_BYTE: prims[i] = (byte) vh.get(o); break;
                        case P_SHORT: prims[i] = (short) vh.get(o); break;
                        default: prims[i] = (char) vh.get(o); break;
                    }
                } else {
                    long v = 0L;
                    try { v = readPrim(pfs[i], pk, o); } catch (IllegalAccessException e) { current.problems.add("read " + pfs[i]); }
                    prims[i] = v;
                }
            }
            if (seen != null) { return new ObjSnap(ci, refs, prims); }
            highWater = Math.max(highWater, nRefs);

            if (old instanceof ObjSnap prev && prev.ci == ci
                    && sameItems(prev.refs, sRefs, nRefs) && samePrims(prev.prims, sPrims, nPrims)) {
                lastReused++;
                return prev;
            }
            lastAllocated++;
            return new ObjSnap(ci, nRefs == 0 ? NO_OBJECTS : Arrays.copyOf(sRefs, nRefs),
                    nPrims == 0 ? NO_LONGS : Arrays.copyOf(sPrims, nPrims));
        }

        private static boolean samePrims(long[] stored, long[] scratch, int n) {
            if (stored.length != n) { return false; }
            for (int i = 0; i < n; i++) { if (stored[i] != scratch[i]) { return false; } }
            return true;
        }

        private void noteBlind(Field f, Object v) {
            if (v instanceof Enum || v instanceof Number || v instanceof CharSequence
                    || v instanceof Boolean || v instanceof Character || v instanceof Class) { return; }
            if (blindSeen.add(f)) { blindSpots.add(f.getDeclaringClass().getSimpleName() + "." + f.getName() + " : " + v.getClass().getName()); }
        }
    }
}
