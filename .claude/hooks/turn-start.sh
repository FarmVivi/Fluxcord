#!/usr/bin/env bash
# UserPromptSubmit hook: remember the sources as they are when the turn starts, so that only changes made during
# the turn need a build (not the user's own edits or a pull). Kept as is while an earlier change is still unverified.
# Prints nothing: the output of this hook would be added to the conversation.
input=$(cat)
. "$(dirname "$0")/lib.sh"
id=$(session)
[ -n "$id" ] || exit 0
find "$state" -type f \( -name 'base-*' -o -name 'pending-*' \) -mtime +7 -delete 2>/dev/null
[ -f "$state/pending-$id" ] && [ -f "$state/base-$id" ] && exit 0
snapshot | save "base-$id"
exit 0
