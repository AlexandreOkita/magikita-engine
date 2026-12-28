#!/bin/sh
# Guard for 0002-cardproperty-fallthrough-memo.patch: every top-level branch test of CardProperty.cardHasProperty must
# read only the property string (else the fall-through memo could skip it). Fails on any new branch of another kind.
# Usage: check-cardproperty.sh <forge checkout>
f="$1/forge-game/src/main/java/forge/game/card/CardProperty.java"
bad=$(awk '/^        if \(property\.equals\("noName"\)\)/{on=1} on && /^        (\} )?(else )?if \(/{print} on && /getCurrentState\(\)\.hasProperty\(property/{exit}' "$f" \
  | grep -v -E '^        (\} )?(else )?if \(\(?property\.(startsWith|equals)\("[^"]*"\)( \|\| property\.(startsWith|equals)\("[^"]*"\))*( *\|\|)?\)?( \{)?( *//.*)?$' \
  | grep -v -F 'property.equals("CanBeSacrificedBy") && spellAbility instanceof SpellAbility' \
  | grep -v -F 'if (FALL_THROUGH.contains(property))' \
  | grep -v -F '!card.getCurrentState().hasProperty(property' )
if [ -n "$bad" ]; then
    echo "cardHasProperty has branch tests that read more than the property string - drop patch 0002 or review:"
    echo "$bad"
    exit 1
fi
echo "cardHasProperty branches: all pure"

# 0008 also memoizes the final dispatch in CardStateProperty. Check every
# top-level test after the color/source preamble, including continued lines.
state="$1/forge-game/src/main/java/forge/game/card/CardStateProperty.java"
awk '
    /final CardTypeView type = cardState.getTypeWithChanges\(\);/ { enabled=1; next }
    enabled && /^        (} else )?if / {
        condition=$0
        while (condition !~ / \{[[:space:]]*$/ && (getline line) > 0) {
            sub(/^[[:space:]]+/, " ", line)
            condition=condition line
        }
        sub(/^        (} else )?if \(/, "", condition)
        sub(/\) \{[[:space:]]*$/, "", condition)
        checked++
        count=split(condition, terms, / \|\| /)
        for (i=1; i<=count; ++i) {
            if (terms[i] !~ /^property\.(startsWith|equals|contains)\("[^"]*"\)$/) {
                print "Review patch 0008 for state-dependent test", condition
                exit 1
            }
        }
    }
    END { if (!checked) { print "Missing CardStateProperty dispatch"; exit 1 } }
' "$state" || exit 1
echo "CardStateProperty branches: all pure"
