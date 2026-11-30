#!/usr/bin/env python3
# TERMAI_RETOOLS_MANAGED_V1
"""Tool selection for RTools: groups, profiles, dependencies, saved choice, chooser UI.

Rules this module keeps:
  * No saved selection means the legacy behaviour: every component is wanted.
    Existing installations are never prompted and never change behaviour.
  * A selection is created only by an explicit user action (the first-run chooser
    or `rtools select`). Explicitly installing tools later extends it.
  * Hard dependencies are added automatically and reported (global-config needs
    opencode and mcp). Everything else is a recommendation, never forced.
  * Pure functions (catalog, resolve, expand) are separate from I/O. The chooser
    takes input_fn/out so it can be tested without a terminal.
"""
import os
import sys
import textwrap

# ── Catalog ────────────────────────────────────────────────────────────────
# Every component of retools.TOOLS belongs to exactly one group (tests enforce it).
GROUPS = {
    'base': ('terminal-shell', 'git', 'curl', 'jq', 'ripgrep', 'file', 'python-venv', 'backup-crypto'),
    'agent': ('opencode', 'rea', 'mcp', 'global-config'),
    'android': ('apktool', 'adb', 'apksigner', 'aapt', 'zipalign', 'jadx'),
    'reverse': ('ghidra', 'kuna', 'radare2', 'binutils', 'hexedit', 'yara', 'exiftool'),
    'firmware': ('binwalk', 'squashfs-tools', 'device-tree-compiler', 'u-boot-tools', 'ubi_reader',
                 'sleuthkit', 'foremost', 'hashdeep', 'testdisk'),
    'web': ('nmap', 'tshark', 'dnsutils', 'netcat', 'ffuf', 'gobuster', 'sqlmap', 'whatweb',
            'nuclei', 'httpx', 'subfinder', 'katana'),
    'dev': ('build-tools', 'sqlite'),
    'gui': ('electron',),
}
GROUP_ORDER = tuple(GROUPS)

PROFILES = {
    'minimal': ('base', 'agent'),
    'android': ('base', 'agent', 'android'),
    'reverse': ('base', 'agent', 'android', 'reverse', 'firmware'),
    'web': ('base', 'agent', 'web'),
    'full': GROUP_ORDER,
}
PROFILE_ORDER = tuple(PROFILES)
DEFAULT_PROFILE = 'minimal'

# Components that need a lot of time, traffic or disk (shown as a warning).
HEAVY = frozenset({'ghidra', 'electron', 'httpx', 'subfinder', 'katana'})

# Hard dependencies only: global-config cannot be written without them.
HARD_DEPS = {'global-config': ('opencode', 'mcp')}

TEXT = {
    'ru': {
        'group': {
            'base': ('Основа', 'оболочка, git, curl, jq, ripgrep'),
            'agent': ('ИИ-агент', 'OpenCode, REA, MCP, настройка агентов'),
            'android': ('Android и APK', 'apktool, adb, jadx, aapt, подпись'),
            'reverse': ('Анализ бинарников', 'Ghidra, Kuna, radare2, yara'),
            'firmware': ('Прошивки и форензика', 'binwalk, squashfs, sleuthkit'),
            'web': ('Веб и сеть', 'nmap, ffuf, sqlmap, nuclei, Go-утилиты'),
            'dev': ('Разработка', 'компиляторы, sqlite'),
            'gui': ('Графика', 'Electron (нужен X11, обычно не нужен)'),
        },
        'profile': {
            'minimal': ('Лёгкий', 'агент и базовые утилиты'),
            'android': ('Android / APK', '+ apktool, adb, jadx'),
            'reverse': ('Реверс-инжиниринг', '+ Ghidra, radare2'),
            'web': ('Веб и сеть', '+ nmap, ffuf, nuclei'),
            'full': ('Всё', 'все компоненты, долго'),
        },
        'ui': {
            'title': 'RTools: что установить?',
            'later': 'Выбор можно изменить позже: rtools select',
            'custom': 'Свой выбор по группам',
            'cancel': 'Отмена',
            'number': 'Номер',
            'bad': 'Не понял. Введите номер из списка.',
            'groups_head': 'Отметьте группы (номера через пробел):',
            'groups_help': 'a — все, n — сброс, Enter — готово',
            'tools_head': 'Отдельные инструменты (номера через пробел):',
            'need_one': 'Нужно выбрать хотя бы один пункт.',
            'plan': 'Будет установлено: {n} из {total}',
            'heavy': 'Долго или много места: {names}',
            'added': 'Добавлено автоматически: {names}',
            'confirm': 'Продолжить? [Д/н], d — детали',
            'yes': ('', 'y', 'yes', 'д', 'да'),
            'no': ('n', 'no', 'н', 'нет'),
            'details': ('d', 'детали', 'details'),
            'cancelled': 'Отменено, ничего не установлено.',
            'saved': 'Выбор сохранён ({profile}): {n} из {total}.',
            'cleared': 'Выбор сброшен: снова устанавливается всё.',
            'none_saved': 'Выбор не сохранён: устанавливается всё.',
            'install_now': 'Установить сейчас? [Д/н]',
            'selected': 'выбрано',
            'custom_name': 'свой набор',
            'usage': 'Использование: rtools select [--list|--show|--clear|--profile ID|--tools A,B,@группа] [--install]',
        },
    },
    'en': {
        'group': {
            'base': ('Base', 'shell, git, curl, jq, ripgrep'),
            'agent': ('AI agent', 'OpenCode, REA, MCP, agent setup'),
            'android': ('Android and APK', 'apktool, adb, jadx, aapt, signing'),
            'reverse': ('Binary analysis', 'Ghidra, Kuna, radare2, yara'),
            'firmware': ('Firmware and forensics', 'binwalk, squashfs, sleuthkit'),
            'web': ('Web and network', 'nmap, ffuf, sqlmap, nuclei, Go tools'),
            'dev': ('Development', 'compilers, sqlite'),
            'gui': ('Graphics', 'Electron (needs X11, usually unnecessary)'),
        },
        'profile': {
            'minimal': ('Light', 'agent and basic utilities'),
            'android': ('Android / APK', '+ apktool, adb, jadx'),
            'reverse': ('Reverse engineering', '+ Ghidra, radare2'),
            'web': ('Web and network', '+ nmap, ffuf, nuclei'),
            'full': ('Everything', 'all components, slow'),
        },
        'ui': {
            'title': 'RTools: what to install?',
            'later': 'You can change this later: rtools select',
            'custom': 'Custom choice by group',
            'cancel': 'Cancel',
            'number': 'Number',
            'bad': 'Not understood. Enter a number from the list.',
            'groups_head': 'Mark groups (numbers separated by spaces):',
            'groups_help': 'a - all, n - clear, Enter - done',
            'tools_head': 'Tools (numbers separated by spaces):',
            'need_one': 'Select at least one item.',
            'plan': 'Will install: {n} of {total}',
            'heavy': 'Slow or large: {names}',
            'added': 'Added automatically: {names}',
            'confirm': 'Continue? [Y/n], d - details',
            'yes': ('', 'y', 'yes'),
            'no': ('n', 'no'),
            'details': ('d', 'details'),
            'cancelled': 'Cancelled, nothing was installed.',
            'saved': 'Selection saved ({profile}): {n} of {total}.',
            'cleared': 'Selection cleared: everything is installed again.',
            'none_saved': 'No saved selection: everything is installed.',
            'install_now': 'Install now? [Y/n]',
            'selected': 'selected',
            'custom_name': 'custom set',
            'usage': 'Usage: rtools select [--list|--show|--clear|--profile ID|--tools A,B,@group] [--install]',
        },
    },
}


def say(*args):
    """print() that flushes at once: during first run stdout is a pipe into `tee`."""
    print(*args, flush=True)


def interactive_input():
    """A person can answer when stdin is a terminal. stdout may be a pipe (`| tee`)."""
    try:
        return sys.stdin.isatty()
    except (AttributeError, ValueError):
        return False


def lang():
    value = (os.environ.get('RTOOLS_LANG') or '').lower()
    if value[:2] in ('ru', 'en'):
        return value[:2]
    for key in ('LC_ALL', 'LC_MESSAGES', 'LANG'):
        text = (os.environ.get(key) or '').lower()
        if text.startswith('en'):
            return 'en'
        if text.startswith('ru'):
            return 'ru'
    return 'ru'


def ui():
    return TEXT[lang()]['ui']


# ── Pure resolution ────────────────────────────────────────────────────────
def check_catalog(all_tools):
    """Return a list of catalog problems (empty means consistent with TOOLS)."""
    problems = []
    seen = {}
    for gid, tools in GROUPS.items():
        for tool in tools:
            if tool in seen:
                problems.append(f'{tool} is in both {seen[tool]} and {gid}')
            seen[tool] = gid
            if tool not in all_tools:
                problems.append(f'{gid}: unknown tool {tool}')
    for tool in all_tools:
        if tool not in seen:
            problems.append(f'{tool} is not in any group')
    for pid, groups in PROFILES.items():
        for gid in groups:
            if gid not in GROUPS:
                problems.append(f'profile {pid}: unknown group {gid}')
    for tool, deps in HARD_DEPS.items():
        for dep in (tool, *deps):
            if dep not in all_tools:
                problems.append(f'dependency table: unknown tool {dep}')
    for lg, data in TEXT.items():
        for gid in GROUPS:
            if gid not in data['group']:
                problems.append(f'{lg}: missing text for group {gid}')
        for pid in PROFILES:
            if pid not in data['profile']:
                problems.append(f'{lg}: missing text for profile {pid}')
    return problems


def order(names, all_tools):
    """Unique names in the installer's own order (light tools first, Ghidra late)."""
    wanted = set(names)
    return [tool for tool in all_tools if tool in wanted]


def with_dependencies(names, all_tools):
    """Add hard dependencies. Returns (ordered tools, [(added tool, needed by)])."""
    chosen = set(names)
    added = []
    changed = True
    while changed:
        changed = False
        for tool in sorted(chosen):
            for dep in HARD_DEPS.get(tool, ()):
                if dep not in chosen:
                    chosen.add(dep)
                    added.append((dep, tool))
                    changed = True
    return order(chosen, all_tools), added


def profile_tools(profile, all_tools):
    if profile not in PROFILES:
        raise ValueError('Unknown profile: ' + str(profile))
    names = [tool for gid in PROFILES[profile] for tool in GROUPS[gid]]
    return order(names, all_tools)


def expand(items, all_tools):
    """Expand tool names and @group references into an ordered tool list."""
    names, unknown = [], []
    for item in items:
        if item.startswith('@'):
            if item[1:] in GROUPS:
                names.extend(GROUPS[item[1:]])
            else:
                unknown.append(item)
        elif item in all_tools:
            names.append(item)
        else:
            unknown.append(item)
    if unknown:
        raise ValueError('Unknown tools or groups: ' + ', '.join(unknown))
    return order(names, all_tools)


def profile_for(tools, all_tools):
    """Name of the profile that exactly equals tools (after dependencies), else 'custom'."""
    wanted = with_dependencies(tools, all_tools)[0]
    for pid in PROFILE_ORDER:
        if with_dependencies(profile_tools(pid, all_tools), all_tools)[0] == wanted:
            return pid
    return 'custom'


def groups_of(tools):
    """Groups fully covered by tools, in catalog order."""
    have = set(tools)
    return [gid for gid in GROUP_ORDER if have.issuperset(GROUPS[gid])]


# ── Saved selection (stored inside the managed state file) ─────────────────
def load(managed):
    try:
        data = managed.load_state()
    except (OSError, ValueError, RuntimeError):
        return None
    selection = data.get('selection')
    if not isinstance(selection, dict) or not isinstance(selection.get('tools'), list):
        return None
    return {'profile': str(selection.get('profile', 'custom')),
            'tools': [tool for tool in selection['tools'] if isinstance(tool, str)]}


def active_tools(managed, all_tools):
    """Components RTools must keep installed and healthy."""
    selection = load(managed)
    if selection is None:
        return list(all_tools)
    chosen = order(selection['tools'], all_tools)
    return chosen or list(all_tools)


def save(managed, profile, tools, all_tools):
    ordered, added = with_dependencies(tools, all_tools)
    if not ordered:
        raise ValueError('Empty selection')
    with managed.exclusive():
        data = managed.load_state()
        data['selection'] = {'profile': profile, 'tools': ordered, 'at': managed.timestamp()}
        managed.save_state(data)
    return ordered, added


def clear(managed):
    with managed.exclusive():
        data = managed.load_state()
        data.pop('selection', None)
        managed.save_state(data)


def is_fresh(managed):
    """True when nothing has been installed yet (so asking is not a surprise)."""
    try:
        data = managed.load_state()
    except (OSError, ValueError, RuntimeError):
        return False
    return not data.get('tools') and not data.get('first_run_complete')


# ── Presentation helpers ───────────────────────────────────────────────────
def _title(kind, ident):
    return TEXT[lang()][kind][ident]


def _wrapped(text, indent=''):
    """Wrap to a phone-sized terminal (46 columns fit a 48-column terminal)."""
    return textwrap.wrap(text, 46, initial_indent=indent, subsequent_indent=indent or '  ') or ['']


def summary_lines(tools, all_tools, added):
    t = ui()
    lines = _wrapped(t['plan'].format(n=len(tools), total=len(all_tools)))
    names = [_title('group', gid)[0] for gid in groups_of(tools)]
    if names:
        lines.extend(_wrapped(', '.join(names), ' '))
    heavy = [tool for tool in tools if tool in HEAVY]
    if heavy:
        lines.extend(_wrapped(t['heavy'].format(names=', '.join(heavy))))
    if added:
        lines.extend(_wrapped(t['added'].format(names=', '.join(f'{dep} ({tool})' for dep, tool in added))))
    return lines


def list_lines(all_tools, selection_tools=None):
    """Full catalog for `rtools select --list`."""
    t = ui()
    chosen = set(selection_tools or ())
    lines = []
    for gid in GROUP_ORDER:
        title, desc = _title('group', gid)
        lines.append(f'@{gid}  {title}: {desc}')
        for tool in GROUPS[gid]:
            mark = '[x]' if tool in chosen else '[ ]'
            lines.append(f'   {mark} {tool}' + ('  !' if tool in HEAVY else ''))
    lines.append('')
    lines.append(' '.join(f'{pid}' for pid in PROFILE_ORDER))
    if selection_tools is not None:
        lines.append(f"({t['selected']}: {len(chosen)})")
    return lines


# ── Interactive chooser ────────────────────────────────────────────────────
def _ask(input_fn, prompt):
    return input_fn(prompt).strip().lower()


def _parse_numbers(text, limit):
    """'1 3,5' -> [1, 3, 5]; None if any token is not a valid number."""
    result = []
    for token in text.replace(',', ' ').split():
        if not token.isdigit() or not 1 <= int(token) <= limit:
            return None
        result.append(int(token))
    return result


def _custom_groups(input_fn, out, preset):
    t = ui()
    marked = set(preset)
    while True:
        out('')
        out(t['groups_head'])
        for index, gid in enumerate(GROUP_ORDER, 1):
            title, desc = _title('group', gid)
            out(f" [{'x' if gid in marked else ' '}] {index} {title} ({len(GROUPS[gid])})")
        out(t['groups_help'])
        answer = _ask(input_fn, '> ')
        if answer == '':
            if marked:
                return [gid for gid in GROUP_ORDER if gid in marked]
            out(t['need_one'])
            continue
        if answer == 'a':
            marked = set(GROUP_ORDER)
            continue
        if answer == 'n':
            marked = set()
            continue
        numbers = _parse_numbers(answer, len(GROUP_ORDER))
        if numbers is None:
            out(t['bad'])
            continue
        for number in numbers:
            gid = GROUP_ORDER[number - 1]
            marked.symmetric_difference_update({gid})


def _custom_tools(input_fn, out, all_tools, preset):
    t = ui()
    marked = set(preset)
    flat = [tool for gid in GROUP_ORDER for tool in GROUPS[gid]]
    while True:
        out('')
        out(t['tools_head'])
        index = 0
        for gid in GROUP_ORDER:
            out(_title('group', gid)[0] + ':')
            for tool in GROUPS[gid]:
                index += 1
                out(f" [{'x' if tool in marked else ' '}] {index:2d} {tool}" + ('  !' if tool in HEAVY else ''))
        out(t['groups_help'])
        answer = _ask(input_fn, '> ')
        if answer == '':
            if marked:
                return order(marked, all_tools)
            out(t['need_one'])
            continue
        if answer == 'a':
            marked = set(flat)
            continue
        if answer == 'n':
            marked = set()
            continue
        numbers = _parse_numbers(answer, len(flat))
        if numbers is None:
            out(t['bad'])
            continue
        for number in numbers:
            marked.symmetric_difference_update({flat[number - 1]})


def choose(all_tools, current_profile=None, input_fn=input, out=say):
    """Ask what to install. Returns (profile id, tools) or None when cancelled."""
    t = ui()
    default = current_profile if current_profile in PROFILES else DEFAULT_PROFILE
    default_number = PROFILE_ORDER.index(default) + 1
    custom_number = len(PROFILE_ORDER) + 1
    while True:
        out('')
        out(t['title'])
        out(t['later'])
        out('')
        for index, pid in enumerate(PROFILE_ORDER, 1):
            title, desc = _title('profile', pid)
            out(f' {index} {title} - {desc}')
        out(f" {custom_number} {t['custom']}")
        out(f" 0 {t['cancel']}")
        try:
            answer = _ask(input_fn, f"{t['number']} [{default_number}]: ")
        except (EOFError, KeyboardInterrupt):
            return None
        if answer == '':
            answer = str(default_number)
        if not answer.isdigit() or not 0 <= int(answer) <= custom_number:
            out(t['bad'])
            continue
        number = int(answer)
        if number == 0:
            return None
        try:
            if number == custom_number:
                groups = _custom_groups(input_fn, out, groups_of(profile_tools(default, all_tools)))
                tools = order([tool for gid in groups for tool in GROUPS[gid]], all_tools)
                profile = profile_for(tools, all_tools)
            else:
                profile = PROFILE_ORDER[number - 1]
                tools = profile_tools(profile, all_tools)
            while True:
                final, added = with_dependencies(tools, all_tools)
                out('')
                for line in summary_lines(final, all_tools, added):
                    out(line)
                reply = _ask(input_fn, t['confirm'] + ': ')
                if reply in t['yes']:
                    return profile, final
                if reply in t['no']:
                    break
                if reply in t['details']:
                    tools = _custom_tools(input_fn, out, all_tools, final)
                    profile = profile_for(tools, all_tools)
                    continue
                out(t['bad'])
        except (EOFError, KeyboardInterrupt):
            return None


# ── Integration entry points ───────────────────────────────────────────────
def prepare(base, managed, chosen, interactive=None, input_fn=input, out=say):
    """Called by `rtools install`. Returns the tool list to install, or None if cancelled.

    * `all` with a saved selection: unchanged (run_install uses the selection).
    * `all` on a fresh interactive first run (stdin is a terminal; stdout may be a
      pipe, as in the app's `| tee` first-run pipeline): ask, save, continue.
    * `@group` names are expanded; explicit tools extend an existing selection.
    * Plain tool names without a selection behave exactly as before.
    """
    all_tools = list(base.TOOLS)
    t = ui()
    if interactive is None:
        interactive = interactive_input()
    selection = load(managed)
    if list(chosen) in ([], ['all']):
        if (selection is None and interactive and is_fresh(managed)
                and not os.environ.get('RTOOLS_NO_SELECT')):
            result = choose(all_tools, None, input_fn, out)
            if result is None:
                out(t['cancelled'])
                return None
            profile, tools = result
            ordered, _ = save(managed, profile, tools, all_tools)
            out(t['saved'].format(profile=_profile_label(profile), n=len(ordered), total=len(all_tools)))
        return ['all']
    names = expand(chosen, all_tools)
    if any(item.startswith('@') for item in chosen):
        names, _ = with_dependencies(names, all_tools)
    if selection is not None:
        merged = order(set(selection['tools']) | set(names), all_tools)
        if merged != order(selection['tools'], all_tools):
            profile = selection['profile'] if selection['profile'] in PROFILES and set(names) <= set(selection['tools']) else 'custom'
            save(managed, profile, merged, all_tools)
    return names


def _profile_label(profile):
    if profile in PROFILES:
        return _title('profile', profile)[0]
    return ui()['custom_name']


def command(base, managed, args, input_fn=input, out=say, install=None):
    """`rtools select ...`. `install` is called (no arguments) for --install / confirmation."""
    t = ui()
    all_tools = list(base.TOOLS)
    args = list(args)
    want_install = False
    if '--install' in args:
        args.remove('--install')
        want_install = True
    problems = check_catalog(all_tools)
    if problems:
        raise ValueError('Tool catalog is inconsistent: ' + '; '.join(problems))

    if args and args[0] == '--list':
        selection = load(managed)
        for line in list_lines(all_tools, selection['tools'] if selection else None):
            out(line)
        return 0
    if args and args[0] == '--show':
        selection = load(managed)
        if selection is None:
            out(t['none_saved'])
            return 0
        ordered = order(selection['tools'], all_tools)
        out(t['saved'].format(profile=_profile_label(selection['profile']), n=len(ordered), total=len(all_tools)))
        out(' '.join(ordered))
        return 0
    if args and args[0] == '--clear':
        clear(managed)
        out(t['cleared'])
        return 0

    profile = None
    tools = None
    if args and args[0] == '--profile':
        if len(args) != 2 or args[1] not in PROFILES:
            out(t['usage'] + '  [' + ', '.join(PROFILE_ORDER) + ']')
            return 2
        profile, tools = args[1], profile_tools(args[1], all_tools)
    elif args and args[0] == '--tools':
        if len(args) != 2:
            out(t['usage'])
            return 2
        tools = expand([x for x in args[1].split(',') if x], all_tools)
        profile = 'custom'
        if not tools:
            out(t['usage'])
            return 2
    elif args:
        out(t['usage'])
        return 2
    else:
        if not interactive_input() and input_fn is input:
            out(t['usage'])
            return 2
        current = load(managed)
        result = choose(all_tools, current['profile'] if current else None, input_fn, out)
        if result is None:
            out(t['cancelled'])
            return 1
        profile, tools = result

    ordered, added = save(managed, profile, tools, all_tools)
    out(t['saved'].format(profile=_profile_label(profile), n=len(ordered), total=len(all_tools)))
    if added:
        out(t['added'].format(names=', '.join(f'{dep} ({tool})' for dep, tool in added)))
    if install is None:
        return 0
    if not want_install and not args:
        try:
            want_install = _ask(input_fn, t['install_now'] + ': ') in t['yes']
        except (EOFError, KeyboardInterrupt):
            want_install = False
    return install() if want_install else 0
