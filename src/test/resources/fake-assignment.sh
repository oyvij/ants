# Strict, opt-in Assignment fixtures. Both fake CLIs source this from their own folder.
# Each Run/Task/instance has its own launch counter and scripts (start.1.jsonl, resume.2.jsonl, ...).
# A fixture can be published after starting the Run. An unregistered call reports its identity within five seconds.
assignment_launch() {
    local session=$1 mode=$2 part key claims
    for part in "$ANTS_RUN" "$ANTS_TASK" "$ANTS_INSTANCE" "$session"; do
        if [[ ! $part =~ ^[A-Za-z0-9_][A-Za-z0-9_.:-]*$ ]]; then
            echo 'Unexpected Assignment launch: missing or invalid identity' >&2
            exit 64
        fi
    done
    key=$ANTS_RUN/$ANTS_TASK/$ANTS_INSTANCE
    mkdir -p "$dir/assignment-sessions"
    if [ "$mode" = resume ]; then
        if [ ! -f "$dir/assignment-sessions/$session" ] || [ "$(cat "$dir/assignment-sessions/$session")" != "$key" ]; then
            echo "Unexpected Assignment resume for $key" >&2
            exit 64
        fi
    elif ! (set -C; printf '%s' "$key" > "$dir/assignment-sessions/$session") 2>/dev/null; then
        echo "Duplicate Assignment session for $key" >&2
        exit 64
    fi

    claims=$dir/assignment-claims/$key
    mkdir -p "$claims" "$dir/assignment-launches/$key"
    n=1
    while ! (set -C; : > "$claims/$n") 2>/dev/null; do n=$((n + 1)); done
    launch=$dir/assignment-launches/$key/$n
    script=$dir/assignments/$key/$mode.$n.jsonl
}

await_assignment_file() {
    local file=$1 reason=$2 deadline=$((SECONDS + ${3:-5}))
    while [ ! -f "$file" ]; do
        if [ "$SECONDS" -ge "$deadline" ]; then
            printf '%s\n' "$reason" >&2
            exit 64
        fi
        sleep 0.05
    done
}
