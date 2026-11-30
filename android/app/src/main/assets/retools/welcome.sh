# TERMAI_RETOOLS_MANAGED_V1
# RTools interactive shell greeting; disabled for noninteractive scripts and dumb terminals.
case "$-" in *i*) ;; *) return 0 ;; esac
[ "${TERM:-dumb}" != dumb ] || return 0
[ "${RTOOLS_WELCOME:-1}" = 1 ] || return 0
# Print the greeting only once per new shell process, not on nested sourced profiles.
[ -z "${RTOOLS_WELCOME_SHOWN:-}" ] || return 0
export RTOOLS_WELCOME_SHOWN=1
# Start the RTools agent in every new interactive terminal (like a CLI agent's first screen).
# Skipped when: already inside the agent, RTOOLS_NO_AGENT is set, autostart is off, the agent is
# not installed, or stdin/stdout is not a terminal. Leaving the agent drops into the normal shell.
rtools_agent_autostart() {
  [ -z "${RTOOLS_AGENT_ACTIVE:-}" ] && [ -z "${RTOOLS_NO_AGENT:-}" ] || return 0
  [ -t 0 ] && [ -t 1 ] || return 0
  _rt_lib=${RTOOLS_LIB:-/usr/local/lib/rtools}
  [ -f "$_rt_lib/rtools-agent.mjs" ] && [ -d "$_rt_lib/node_modules/@opencode/sdk" ] || return 0
  _rt_cfg=${XDG_CONFIG_HOME:-${HOME:-/root}/.config}/rtools-agent/autostart
  [ "$(cat "$_rt_cfg" 2>/dev/null)" != off ] || return 0
  rtools agent || printf '%s\n' 'rtools agent exited with an error; continuing in the shell.' >&2
  return 0
}
if [ "${RTOOLS_COLOR:-1}" = 0 ]; then
  printf '   RTOOLS | Ubuntu ARM64 | rtools menu | opencode\n\n'
  rtools_agent_autostart
  return 0
fi
printf '\033[1;31m   ╭────────────────────────────╮\033[0m\n'
printf '\033[1;31m   │\033[1;34m  ◆  R T O O L S   ARM64   \033[1;31m│\033[0m\n'
printf '\033[1;31m   ╰────────────────────────────╯\033[0m\n'
printf '\033[2;37m   Ubuntu PRoot  •  rtools menu  •  opencode\033[0m\n\n'
# ANSI prompts and familiar Unix command colours. Keep them shell-local; never
# replace .bashrc, user aliases, projects, or existing user configuration.
if [ -n "${BASH_VERSION:-}" ]; then
  PS1='\[\e[1;31m\]┌─\[\e[1;36m\]\u\[\e[0;37m\]@\[\e[1;31m\]rtools\[\e[0;37m\] \[\e[1;34m\]\w\[\e[0m\]\n\[\e[1;31m\]└─\[\e[1;31m\]❯ \[\e[0m\]'
  export PS1
fi
alias ls='ls --color=auto' 2>/dev/null || :
alias grep='grep --color=auto' 2>/dev/null || :
rtools_agent_autostart
