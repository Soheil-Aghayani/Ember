import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';

import 'ember_api.dart';
import 'ember_ui.dart';

class SettingsScreen extends StatefulWidget {
  const SettingsScreen({super.key, required this.ui, required this.onOpenHome});

  final EmberUi ui;
  final VoidCallback onOpenHome;

  @override
  State<SettingsScreen> createState() => _SettingsScreenState();
}

class _SettingsScreenState extends State<SettingsScreen> {
  EmberUi get ui => widget.ui;
  VoidCallback get onOpenHome => widget.onOpenHome;

  bool _diagnosticsRunning = false;
  int _firefoxRelayRevision = 0;
  String? _category;

  @override
  Widget build(BuildContext context) {
    final state = ui.state;
    final copy = ui.strings;
    final labels = {
      'off': copy.get('appsAll'),
      'skip': copy.get('appsSkip'),
      'only': copy.get('appsOnly'),
    };
    final descriptions = {
      'skip': copy.get('appsSkipHelp'),
      'only': copy.get('appsOnlyHelp'),
    };

    final categories = {
      'appearance': ('sun_2', 'settingsAppearanceSummary'),
      'settingsConnection': ('power', 'settingsConnectionSummary'),
      'apps': ('server_2', 'settingsAppsSummary'),
      'settingsData': ('file_text', 'settingsDataSummary'),
      'firefoxVpnTitle': ('global', 'settingsFirefoxSummary'),
      'settingsTools': ('settings', 'settingsToolsSummary'),
    };
    final category = _category;
    return PopScope(
      canPop: category == null,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop && category != null) setState(() => _category = null);
      },
      child: ListView(
        key: PageStorageKey('settings-${category ?? 'menu'}'),
        padding: const EdgeInsets.fromLTRB(12, 4, 12, 24),
        children: [
          if (category == null) ...[
            EmberPageHeader(copy.get('settings')),
            const SizedBox(height: 4),
            LayoutBuilder(
              builder: (context, constraints) {
                final columns = constraints.maxWidth >= 720 ? 3 : 2;
                return GridView.builder(
                  shrinkWrap: true,
                  physics: const NeverScrollableScrollPhysics(),
                  itemCount: categories.length,
                  gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
                    crossAxisCount: columns,
                    crossAxisSpacing: 10,
                    mainAxisSpacing: 10,
                    mainAxisExtent: 154,
                  ),
                  itemBuilder: (context, index) {
                    final entry = categories.entries.elementAt(index);
                    return _categoryTile(
                      context,
                      copy.get(entry.key),
                      entry.value.$1,
                      copy.get(entry.value.$2),
                      entry.key,
                    );
                  },
                );
              },
            ),
          ] else ...[
            Align(
              alignment: AlignmentDirectional.centerStart,
              child: TextButton.icon(
                onPressed: () => setState(() => _category = null),
                icon: SolarIcon(
                  Directionality.of(context) == TextDirection.rtl
                      ? 'alt_arrow_right'
                      : 'alt_arrow_left',
                ),
                label: Text(copy.get('settings')),
              ),
            ),
            EmberPageHeader(copy.get(category)),
            const SizedBox(height: 8),
          ],
          if (category == 'appearance') ...[
            _sectionTitle(context, copy.get('settingsLanguage')),
            EmberCard(
              padding: const EdgeInsets.symmetric(vertical: 4),
              child: _languageOptions(context),
            ),
            const SizedBox(height: 14),
            _sectionTitle(
              context,
              copy.get('appearance'),
              help: copy.get('appearanceHelp'),
            ),
            EmberCard(
              padding: EdgeInsets.zero,
              child: PopupMenuButton<String>(
                tooltip: copy.get('appearance'),
                onSelected: ui.onAppearanceChanged,
                itemBuilder: (context) => [
                  for (final appearance in EmberUi.appearanceOptions)
                    PopupMenuItem(
                      value: appearance,
                      child: Row(
                        children: [
                          Expanded(
                            child: Text(copy.appearanceLabel(appearance)),
                          ),
                          if (appearance == ui.appearance) ...[
                            const SizedBox(width: 10),
                            SolarIcon(
                              'check_circle',
                              size: 19,
                              color: Theme.of(context).colorScheme.primary,
                            ),
                          ],
                        ],
                      ),
                    ),
                ],
                child: Padding(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 16,
                    vertical: 13,
                  ),
                  child: Row(
                    children: [
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              copy.appearanceLabel(ui.appearance),
                              style: Theme.of(context).textTheme.titleMedium,
                            ),
                          ],
                        ),
                      ),
                      const SizedBox(width: 12),
                      SolarIcon(
                        'alt_arrow_down',
                        size: 21,
                        color: Theme.of(context).colorScheme.onSurfaceVariant,
                      ),
                    ],
                  ),
                ),
              ),
            ),
            const SizedBox(height: 14),
          ],
          if (category == 'settingsConnection') ...[
            EmberCard(
              padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
              child: SwitchListTile(
                contentPadding: EdgeInsets.zero,
                value: state.autoFailover,
                onChanged: (enabled) =>
                    ui.run(() => ui.api.setAutoFailover(enabled)),
                title: Row(
                  children: [
                    Expanded(child: Text(copy.get('autoSwitch'))),
                    _helpButton(
                      copy.get('autoSwitch'),
                      copy.get('autoSwitchHelp'),
                    ),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 8),
            EmberActionTile(
              icon: 'refresh',
              title: copy.get('autoReconnectTitle'),
              helpText: copy.get('autoReconnectHelp'),
              helpTooltip: copy.get('moreInfo'),
              helpConfirmLabel: copy.get('gotIt'),
              onPressed: () => ui.run(() => ui.api.openAlwaysOnSettings()),
            ),
            const SizedBox(height: 14),
          ],
          if (category == 'apps') ...[
            _sectionTitle(
              context,
              copy.get('apps'),
              help: copy.get('appsApply'),
            ),
            EmberCard(
              padding: const EdgeInsets.symmetric(vertical: 4),
              child: RadioGroup<String>(
                groupValue: state.appMode,
                onChanged: (value) {
                  if (value != null) ui.run(() => ui.api.setAppMode(value));
                },
                child: Column(
                  children: [
                    for (final mode in ['off', 'skip', 'only'])
                      RadioListTile<String>(
                        value: mode,
                        title: Text(labels[mode]!),
                        secondary: descriptions[mode] == null
                            ? null
                            : _helpButton(labels[mode]!, descriptions[mode]!),
                        controlAffinity: ListTileControlAffinity.leading,
                      ),
                  ],
                ),
              ),
            ),
            Row(
              children: [
                Expanded(
                  child: Text(
                    copy.get('appsInList'),
                    style: Theme.of(context).textTheme.titleMedium,
                  ),
                ),
                IconButton.filledTonal(
                  tooltip: copy.get('addApp'),
                  onPressed: () => _showAppPicker(context),
                  icon: const SolarIcon('add_circle'),
                ),
              ],
            ),
            const SizedBox(height: 6),
            EmberCard(
              padding: const EdgeInsets.symmetric(vertical: 4),
              child: state.appPackages.isEmpty
                  ? Padding(
                      padding: const EdgeInsets.all(16),
                      child: Text(
                        copy.get('noApps'),
                        style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                          color: Theme.of(context).colorScheme.onSurfaceVariant,
                        ),
                      ),
                    )
                  : Column(
                      children: [
                        for (final packageName
                            in (state.appPackages.toList()..sort()))
                          ListTile(
                            title: Text(packageName),
                            trailing: IconButton(
                              tooltip: copy.get('remove'),
                              onPressed: () => ui.run(
                                () => ui.api.setAppPackages(
                                  state.appPackages.difference({packageName}),
                                ),
                              ),
                              icon: const SolarIcon('trash_bin_trash'),
                            ),
                          ),
                      ],
                    ),
            ),
            const SizedBox(height: 14),
          ],
          if (category == 'settingsData') ...[
            _sectionTitle(
              context,
              copy.get('profiles'),
              help: copy.get('profilesHelp'),
            ),
            _ProfilesSection(ui: ui),
            const SizedBox(height: 14),
            _sectionTitle(
              context,
              copy.get('backupTitle'),
              help: copy.get('backupHelp'),
            ),
            _BackupSection(ui: ui),
            const SizedBox(height: 14),
          ],
          if (category == 'firefoxVpnTitle') ...[
            _sectionTitle(
              context,
              copy.get('firefoxRelayTitle'),
              help:
                  '${copy.get('firefoxRelayHelp')}\n\n${copy.get('firefoxRelayGuide')}',
            ),
            _FirefoxRelaySection(
              ui: ui,
              onChanged: () => setState(() => _firefoxRelayRevision++),
            ),
            const SizedBox(height: 14),
            _FirefoxAccountSection(
              key: ValueKey(_firefoxRelayRevision),
              ui: ui,
            ),
            const SizedBox(height: 14),
            if (state.isTv) _tvVpnCard(context) else _firefoxVpnCard(context),
            const SizedBox(height: 14),
          ],
          if (category == 'settingsTools') ...[
            if (!state.isTv) ...[
              EmberActionTile(
                icon: 'power',
                title: copy.get('addTileTitle'),
                helpText: copy.get('addTileHelp'),
                helpTooltip: copy.get('moreInfo'),
                helpConfirmLabel: copy.get('gotIt'),
                onPressed: _requestTile,
              ),
              const SizedBox(height: 8),
              EmberActionTile(
                icon: 'global',
                title: copy.get('addWidgetTitle'),
                helpText: copy.get('addWidgetHelp'),
                helpTooltip: copy.get('moreInfo'),
                helpConfirmLabel: copy.get('gotIt'),
                onPressed: _requestWidget,
              ),
              const SizedBox(height: 8),
            ],
            EmberActionTile(
              icon: 'settings',
              title: copy.get('keepBgTitle'),
              helpText: copy.get('keepBgHelp'),
              helpTooltip: copy.get('moreInfo'),
              helpConfirmLabel: copy.get('gotIt'),
              onPressed: () => ui.run(() => ui.api.openBatterySettings()),
            ),
            const SizedBox(height: 8),
            EmberActionTile(
              icon: 'info_circle',
              title: copy.get('diagnosticsTitle'),
              subtitle: _diagnosticsRunning
                  ? copy.get('diagnosticsRunning')
                  : null,
              helpText: copy.get('diagnosticsHelp'),
              helpTooltip: copy.get('moreInfo'),
              helpConfirmLabel: copy.get('gotIt'),
              loading: _diagnosticsRunning,
              onPressed: () => _runDiagnostics(context),
            ),
          ],
        ],
      ),
    );
  }

  Widget _tvVpnCard(BuildContext context) {
    final copy = ui.strings;
    final colors = Theme.of(context).colorScheme;
    return EmberCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  copy.get('firefoxVpnTvTitle'),
                  style: Theme.of(context).textTheme.titleMedium,
                ),
              ),
              _helpButton(
                copy.get('firefoxVpnTvTitle'),
                copy.get('firefoxVpnTvHelp'),
              ),
            ],
          ),
          const SizedBox(height: 12),
          SizedBox(
            width: double.infinity,
            child: FilledButton.icon(
              onPressed: onOpenHome,
              icon: SolarIcon('home', color: colors.onPrimary),
              label: Text(copy.get('useEmberOnTv')),
            ),
          ),
        ],
      ),
    );
  }

  Widget _firefoxVpnCard(BuildContext context) {
    final copy = ui.strings;
    final colors = Theme.of(context).colorScheme;
    return EmberCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  copy.get('firefoxVpnTitle'),
                  style: Theme.of(context).textTheme.titleMedium,
                ),
              ),
              _helpButton(
                copy.get('firefoxVpnTitle'),
                '${copy.get('firefoxVpnSteps')}\n\n${copy.get('firefoxVpnLimit')}',
              ),
            ],
          ),
          const SizedBox(height: 12),
          SizedBox(
            width: double.infinity,
            child: FilledButton.icon(
              onPressed: _openFirefoxVpn,
              icon: SolarIcon('global', color: colors.onPrimary),
              label: Text(copy.get('openFirefox')),
            ),
          ),
        ],
      ),
    );
  }

  Future<void> _openFirefoxVpn() async {
    final openedFirefox = await ui.run(() => ui.api.openFirefoxVpn());
    if (openedFirefox == false) {
      ui.tell(ui.strings.get('firefoxNotInstalled'));
    }
  }

  Widget _languageOptions(BuildContext context) => RadioGroup<String>(
    groupValue: ui.state.language,
    onChanged: (value) {
      if (value != null) {
        ui.run(
          () => ui.api.setLanguage(value),
          success: ui.strings.get('languageChanged'),
        );
      }
    },
    child: Column(
      children: [
        _languageOption('system', ui.strings.get('system')),
        _languageOption('en', ui.strings.get('english')),
        _languageOption('fa', ui.strings.get('persian')),
      ],
    ),
  );

  Widget _languageOption(String code, String label) => RadioListTile<String>(
    value: code,
    title: Text(label),
    controlAffinity: ListTileControlAffinity.leading,
  );

  Widget _helpButton(String title, String message) => EmberHelpButton(
    title: title,
    message: message,
    tooltip: ui.strings.get('moreInfo'),
    confirmLabel: ui.strings.get('gotIt'),
  );

  Widget _categoryTile(
    BuildContext context,
    String label,
    String icon,
    String summary,
    String category,
  ) {
    final colors = Theme.of(context).colorScheme;
    return EmberCard(
      padding: EdgeInsets.zero,
      child: InkWell(
        borderRadius: BorderRadius.circular(18),
        onTap: () => setState(() => _category = category),
        child: Padding(
          padding: const EdgeInsets.all(14),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              DecoratedBox(
                decoration: BoxDecoration(
                  color: colors.primary.withValues(alpha: 0.12),
                  borderRadius: BorderRadius.circular(12),
                ),
                child: Padding(
                  padding: const EdgeInsets.all(8),
                  child: EmberNavigationIcon(
                    name: icon,
                    appearance: ui.appearance,
                    color: colors.primary,
                    kitKatSize: 22,
                  ),
                ),
              ),
              const Spacer(),
              Text(
                label,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: Theme.of(context).textTheme.titleSmall,
              ),
              const SizedBox(height: 3),
              Text(
                summary,
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
                style: Theme.of(context).textTheme.bodySmall
                    ?.copyWith(color: colors.onSurfaceVariant),
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _sectionTitle(
    BuildContext context,
    String title, {
    String? help,
    Key? key,
  }) => Padding(
    key: key,
    padding: const EdgeInsets.fromLTRB(8, 4, 8, 8),
    child: Row(
      children: [
        Expanded(
          child: Text(
            title,
            style: Theme.of(context).textTheme.titleMedium?.copyWith(
              color: Theme.of(context).colorScheme.onSurfaceVariant,
            ),
          ),
        ),
        if (help != null) _helpButton(title, help),
      ],
    ),
  );

  Future<void> _showAppPicker(BuildContext context) async {
    final appsFuture = ui.api.listApps();
    final search = TextEditingController();
    await showDialog<void>(
      context: context,
      builder: (context) => StatefulBuilder(
        builder: (context, setDialogState) => AlertDialog(
          title: Text(ui.strings.get('addApp')),
          content: SizedBox(
            width: 520,
            height: 460,
            child: Column(
              children: [
                TextField(
                  controller: search,
                  autofocus: true,
                  decoration: InputDecoration(
                    labelText: ui.strings.get('search'),
                    prefixIcon: const Padding(
                      padding: EdgeInsets.all(12),
                      child: SolarIcon('magnifier'),
                    ),
                    border: const OutlineInputBorder(),
                  ),
                  onChanged: (_) => setDialogState(() {}),
                ),
                const SizedBox(height: 10),
                Expanded(
                  child: FutureBuilder<List<EmberAppChoice>>(
                    future: appsFuture,
                    builder: (context, snapshot) {
                      if (snapshot.connectionState != ConnectionState.done) {
                        return const Center(child: CircularProgressIndicator());
                      }
                      if (!snapshot.hasData || snapshot.data!.isEmpty) {
                        return Center(child: Text(ui.strings.get('noApps')));
                      }
                      final choices = snapshot.data!
                          .where(
                            (app) =>
                                !ui.state.appPackages.contains(app.packageName),
                          )
                          .where(
                            (app) => app.label.toLowerCase().contains(
                              search.text.toLowerCase(),
                            ),
                          )
                          .toList();
                      return ListView.builder(
                        itemCount: choices.length,
                        itemBuilder: (context, index) {
                          final app = choices[index];
                          return ListTile(
                            leading: const SolarIcon('global'),
                            title: Text(app.label),
                            onTap: () {
                              final packages = {
                                ...ui.state.appPackages,
                                app.packageName,
                              };
                              ui.run(() => ui.api.setAppPackages(packages));
                              Navigator.pop(context);
                            },
                          );
                        },
                      );
                    },
                  ),
                ),
              ],
            ),
          ),
          actions: [
            TextButton.icon(
              onPressed: () => Navigator.pop(context),
              icon: const SolarIcon('close'),
              label: Text(ui.strings.get('close')),
            ),
          ],
        ),
      ),
    );
    search.dispose();
  }

  Future<void> _requestTile() async {
    final added = await ui.run(() => ui.api.requestTile());
    if (added == false) ui.tell(ui.strings.get('addTileManual'));
  }

  Future<void> _requestWidget() async {
    final added = await ui.run(() => ui.api.requestWidget());
    if (added == false) ui.tell(ui.strings.get('addWidgetManual'));
  }

  Future<void> _runDiagnostics(BuildContext context) async {
    if (_diagnosticsRunning) return;
    setState(() => _diagnosticsRunning = true);
    try {
      final result = await ui.run(() => ui.api.runDiagnostics());
      if (result == null || !mounted || !context.mounted) return;
      await showDialog<void>(
        context: context,
        builder: (dialogContext) => AlertDialog(
          title: Text(ui.strings.get('diagnosticsTitle')),
          content: SizedBox(
            width: 560,
            child: SingleChildScrollView(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(ui.strings.get('diagnosticsPrivacy')),
                  if (result.directIp != null) ...[
                    const SizedBox(height: 12),
                    Text(
                      ui.strings.get('outsideIp'),
                      style: Theme.of(context).textTheme.labelLarge,
                    ),
                    SelectableText(result.directIp!),
                  ],
                  if (result.tunnelIp != null) ...[
                    const SizedBox(height: 8),
                    Text(
                      ui.strings.get('tunnelIp'),
                      style: Theme.of(context).textTheme.labelLarge,
                    ),
                    SelectableText(result.tunnelIp!),
                  ],
                  if (result.directIp == null && result.tunnelIp == null) ...[
                    const SizedBox(height: 12),
                    Text(
                      '${ui.strings.get('outsideIp')}: ${ui.strings.get('ipUnavailable')}',
                    ),
                  ],
                  const SizedBox(height: 12),
                  SelectableText(result.report),
                ],
              ),
            ),
          ),
          actions: [
            TextButton.icon(
              onPressed: () async {
                await Clipboard.setData(ClipboardData(text: result.report));
                if (dialogContext.mounted) Navigator.pop(dialogContext);
                ui.tell(ui.strings.get('copied'));
              },
              icon: const SolarIcon('copy'),
              label: Text(ui.strings.get('copy')),
            ),
            TextButton.icon(
              onPressed: () => Navigator.pop(dialogContext),
              icon: const SolarIcon('close'),
              label: Text(ui.strings.get('close')),
            ),
          ],
        ),
      );
    } finally {
      if (mounted) setState(() => _diagnosticsRunning = false);
    }
  }
}

class _FirefoxRelaySection extends StatefulWidget {
  const _FirefoxRelaySection({required this.ui, required this.onChanged});

  final EmberUi ui;
  final VoidCallback onChanged;

  @override
  State<_FirefoxRelaySection> createState() => _FirefoxRelaySectionState();
}

class _FirefoxRelaySectionState extends State<_FirefoxRelaySection> {
  late final TextEditingController _endpoint = TextEditingController();
  late final TextEditingController _secret = TextEditingController();
  bool _loading = true;
  bool _hasSecret = false;
  bool _sharedEnabled = false;
  bool _saving = false;
  bool _testing = false;
  String? _status;

  EmberUi get ui => widget.ui;

  @override
  void initState() {
    super.initState();
    _load();
  }

  @override
  void dispose() {
    _endpoint.dispose();
    _secret.dispose();
    super.dispose();
  }

  Future<void> _load() async {
    final settings = await ui.run(() => ui.api.getFirefoxRelaySettings());
    if (!mounted) return;
    if (settings != null) {
      setState(() {
        _endpoint.text = settings.endpoint;
        _hasSecret = settings.hasSecret;
        _sharedEnabled = settings.sharedEnabled;
        _loading = false;
      });
    } else {
      setState(() => _loading = false);
    }
  }

  Future<void> _save() async {
    setState(() => _saving = true);
    final saved = await ui.run(
      () => ui.api.saveFirefoxRelay(_endpoint.text, _secret.text),
    );
    if (!mounted) return;
    if (saved == true) {
      setState(() {
        _hasSecret = true;
        _secret.clear();
        _status = ui.strings.get('firefoxRelaySaved');
      });
      widget.onChanged();
    }
    setState(() => _saving = false);
  }

  Future<void> _test() async {
    setState(() {
      _testing = true;
      _status = null;
    });
    final ready = await ui.run(
      () => ui.api.testFirefoxRelay(_endpoint.text, _secret.text),
    );
    if (!mounted) return;
    if (ready != null) {
      setState(
        () => _status = ui.strings.get(
          ready ? 'firefoxRelayReady' : 'firefoxRelayFailed',
        ),
      );
    }
    setState(() => _testing = false);
  }

  Future<void> _toggleSharedRelay(bool enabled) async {
    setState(() => _saving = true);
    final saved = await ui.run(
      () => ui.api.setFirefoxSharedRelayEnabled(enabled),
    );
    if (!mounted) return;
    if (saved == true) {
      setState(() {
        _sharedEnabled = enabled;
        _status = ui.strings.get(
          enabled ? 'firefoxRelaySharedEnabled' : 'firefoxRelaySharedDisabled',
        );
      });
      widget.onChanged();
    }
    setState(() => _saving = false);
  }

  Future<void> _testSharedRelay() async {
    setState(() {
      _testing = true;
      _status = null;
    });
    final ready = await ui.run(() => ui.api.testFirefoxSharedRelay());
    if (!mounted) return;
    if (ready != null) {
      setState(
        () => _status = ui.strings.get(
          ready ? 'firefoxRelaySharedReady' : 'firefoxRelaySharedFailed',
        ),
      );
    }
    setState(() => _testing = false);
  }

  Future<void> _remove() async {
    final removed = await ui.run(() => ui.api.clearFirefoxRelay());
    if (!mounted || removed != true) return;
    setState(() {
      _endpoint.clear();
      _secret.clear();
      _hasSecret = false;
      _status = ui.strings.get('firefoxRelayRemoved');
    });
    widget.onChanged();
  }

  @override
  Widget build(BuildContext context) {
    final copy = ui.strings;
    final colors = Theme.of(context).colorScheme;
    return EmberCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SwitchListTile.adaptive(
            contentPadding: EdgeInsets.zero,
            value: _sharedEnabled,
            onChanged: _loading || _saving ? null : _toggleSharedRelay,
            title: Row(
              children: [
                Expanded(child: Text(copy.get('firefoxRelaySharedTitle'))),
                EmberHelpButton(
                  title: copy.get('firefoxRelaySharedTitle'),
                  message: copy.get('firefoxRelaySharedHelp'),
                  tooltip: copy.get('moreInfo'),
                  confirmLabel: copy.get('gotIt'),
                ),
              ],
            ),
          ),
          OutlinedButton.icon(
            onPressed: _loading || _saving || _testing
                ? null
                : _testSharedRelay,
            icon: _testing
                ? const SizedBox.square(
                    dimension: 18,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  )
                : const SolarIcon('check_circle'),
            label: Text(copy.get('firefoxRelaySharedTest')),
          ),
          const SizedBox(height: 14),
          TextField(
            controller: _endpoint,
            enabled: !_loading && !_saving,
            keyboardType: TextInputType.url,
            textInputAction: TextInputAction.next,
            decoration: InputDecoration(
              labelText: copy.get('firefoxRelayEndpoint'),
              border: const OutlineInputBorder(),
            ),
          ),
          const SizedBox(height: 10),
          TextField(
            controller: _secret,
            enabled: !_loading && !_saving,
            obscureText: true,
            autocorrect: false,
            enableSuggestions: false,
            decoration: InputDecoration(
              labelText: copy.get('firefoxRelaySecret'),
              helperText: _hasSecret
                  ? copy.get('firefoxRelaySecretSaved')
                  : null,
              border: const OutlineInputBorder(),
            ),
          ),
          if (_status != null) ...[
            const SizedBox(height: 10),
            Text(_status!, style: Theme.of(context).textTheme.bodyMedium),
          ],
          const SizedBox(height: 12),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              FilledButton.icon(
                onPressed: _loading || _saving ? null : _save,
                icon: _saving
                    ? const SizedBox.square(
                        dimension: 18,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      )
                    : SolarIcon('check_circle', color: colors.onPrimary),
                label: Text(copy.get('firefoxRelaySave')),
              ),
              OutlinedButton.icon(
                onPressed: _loading || _saving || _testing ? null : _test,
                icon: _testing
                    ? const SizedBox.square(
                        dimension: 18,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      )
                    : const SolarIcon('check_circle'),
                label: Text(copy.get('firefoxRelayTest')),
              ),
              if (_hasSecret)
                TextButton.icon(
                  onPressed: _loading || _saving ? null : _remove,
                  icon: const SolarIcon('trash_bin_trash'),
                  label: Text(copy.get('firefoxRelayRemove')),
                ),
            ],
          ),
        ],
      ),
    );
  }
}

class _ProfilesSection extends StatefulWidget {
  const _ProfilesSection({required this.ui});

  final EmberUi ui;

  @override
  State<_ProfilesSection> createState() => _ProfilesSectionState();
}

class _ProfilesSectionState extends State<_ProfilesSection> {
  final _name = TextEditingController();

  @override
  void dispose() {
    _name.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final ui = widget.ui;
    final state = ui.state;
    final copy = ui.strings;
    return EmberCard(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Column(
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(12, 8, 8, 8),
            child: Row(
              children: [
                Expanded(
                  child: TextField(
                    controller: _name,
                    maxLength: 36,
                    textInputAction: TextInputAction.done,
                    onSubmitted: (_) => _save(),
                    decoration: InputDecoration(
                      labelText: copy.get('profileName'),
                      counterText: '',
                      border: const OutlineInputBorder(),
                    ),
                  ),
                ),
                const SizedBox(width: 8),
                IconButton.filledTonal(
                  tooltip: copy.get('saveProfile'),
                  onPressed: _save,
                  icon: const SolarIcon('check_circle'),
                ),
              ],
            ),
          ),
          if (state.profiles.isEmpty)
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 4, 16, 14),
              child: Align(
                alignment: AlignmentDirectional.centerStart,
                child: Text(
                  copy.get('noProfiles'),
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: Theme.of(context).colorScheme.onSurfaceVariant,
                  ),
                ),
              ),
            )
          else
            for (final profile in state.profiles)
              ListTile(
                title: Text(profile.name),
                subtitle: Text(
                  '${profile.appMode} · ${profile.appPackages.length} ${copy.get('apps')}',
                ),
                leading: const SolarIcon('global'),
                trailing: Wrap(
                  spacing: 4,
                  children: [
                    IconButton(
                      tooltip: copy.get('applyProfile'),
                      onPressed: () async {
                        final done = await ui.run(
                          () => ui.api.applyProfile(profile.id),
                        );
                        if (done == true) ui.tell(copy.get('profileApplied'));
                      },
                      icon: const SolarIcon('check_circle'),
                    ),
                    IconButton(
                      tooltip: copy.get('remove'),
                      onPressed: () =>
                          ui.run(() => ui.api.deleteProfile(profile.id)),
                      icon: const SolarIcon('trash_bin_trash'),
                    ),
                  ],
                ),
              ),
        ],
      ),
    );
  }

  Future<void> _save() async {
    final ui = widget.ui;
    if (_name.text.trim().isEmpty) return;
    final saved = await ui.run(() => ui.api.saveProfile(_name.text.trim()));
    if (saved != null) {
      _name.clear();
      ui.tell(ui.strings.get('profileSaved'));
    }
  }
}

class _BackupSection extends StatelessWidget {
  const _BackupSection({required this.ui});

  final EmberUi ui;

  @override
  Widget build(BuildContext context) => EmberCard(
    padding: const EdgeInsets.symmetric(vertical: 4),
    child: Column(
      children: [
        ListTile(
          leading: const SolarIcon('copy'),
          title: Text(ui.strings.get('createBackup')),
          onTap: () => _run(context, restore: false),
        ),
        const Divider(height: 1),
        ListTile(
          leading: const SolarIcon('refresh'),
          title: Text(ui.strings.get('restoreBackup')),
          onTap: () => _run(context, restore: true),
        ),
      ],
    ),
  );

  Future<void> _run(BuildContext context, {required bool restore}) async {
    final password = await _passwordDialog(context, restore: restore);
    if (password == null) return;
    final done = await ui.run(
      () => restore
          ? ui.api.importBackup(password)
          : ui.api.exportBackup(password),
    );
    if (done == true) {
      ui.tell(ui.strings.get(restore ? 'backupRestored' : 'backupExported'));
    }
  }

  Future<String?> _passwordDialog(
    BuildContext context, {
    required bool restore,
  }) async {
    final password = TextEditingController();
    final confirm = TextEditingController();
    String? error;
    final result = await showDialog<String>(
      context: context,
      builder: (dialogContext) => StatefulBuilder(
        builder: (dialogContext, setDialogState) => AlertDialog(
          title: Text(
            ui.strings.get(restore ? 'restoreBackup' : 'createBackup'),
          ),
          content: SizedBox(
            width: 460,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Text(ui.strings.get('backupPasswordHelp')),
                const SizedBox(height: 14),
                TextField(
                  controller: password,
                  autofocus: true,
                  obscureText: true,
                  decoration: InputDecoration(
                    labelText: ui.strings.get('backupPassword'),
                    border: const OutlineInputBorder(),
                  ),
                ),
                if (!restore) ...[
                  const SizedBox(height: 10),
                  TextField(
                    controller: confirm,
                    obscureText: true,
                    onSubmitted: (_) => _submit(
                      dialogContext,
                      restore,
                      password,
                      confirm,
                      setDialogState,
                      (value) => error = value,
                    ),
                    decoration: InputDecoration(
                      labelText: ui.strings.get('confirmBackupPassword'),
                      border: const OutlineInputBorder(),
                    ),
                  ),
                ],
                if (error != null) ...[
                  const SizedBox(height: 8),
                  Align(
                    alignment: AlignmentDirectional.centerStart,
                    child: Text(
                      error!,
                      style: TextStyle(
                        color: Theme.of(context).colorScheme.error,
                      ),
                    ),
                  ),
                ],
              ],
            ),
          ),
          actions: [
            TextButton.icon(
              onPressed: () => Navigator.pop(dialogContext),
              icon: const SolarIcon('close'),
              label: Text(ui.strings.get('cancel')),
            ),
            FilledButton.icon(
              onPressed: () => _submit(
                dialogContext,
                restore,
                password,
                confirm,
                setDialogState,
                (value) => error = value,
              ),
              icon: const SolarIcon('check_circle', color: Colors.white),
              label: Text(
                ui.strings.get(restore ? 'restoreBackup' : 'createBackup'),
              ),
            ),
          ],
        ),
      ),
    );
    password.dispose();
    confirm.dispose();
    return result;
  }

  void _submit(
    BuildContext context,
    bool restore,
    TextEditingController password,
    TextEditingController confirm,
    StateSetter setState,
    ValueChanged<String?> setError,
  ) {
    if (password.text.runes.length < 8 || password.text.runes.length > 128) {
      setState(() => setError(ui.strings.get('passwordTooShort')));
      return;
    }
    if (!restore && password.text != confirm.text) {
      setState(() => setError(ui.strings.get('passwordMismatch')));
      return;
    }
    Navigator.pop(context, password.text);
  }
}

class _FirefoxAccountSection extends StatefulWidget {
  const _FirefoxAccountSection({super.key, required this.ui});

  final EmberUi ui;

  @override
  State<_FirefoxAccountSection> createState() => _FirefoxAccountSectionState();
}

class _FirefoxAccountSectionState extends State<_FirefoxAccountSection> {
  final _email = TextEditingController();
  final _password = TextEditingController();
  final _code = TextEditingController();
  FirefoxVpnStatus? _status;
  bool _loading = true;
  bool _busy = false;
  bool _passwordVisible = false;
  String? _message;

  EmberUi get ui => widget.ui;

  @override
  void initState() {
    super.initState();
    _load();
  }

  @override
  void dispose() {
    _email.dispose();
    _password.dispose();
    _code.dispose();
    super.dispose();
  }

  Future<void> _load() async {
    final status = await ui.run(() => ui.api.getFirefoxVpnState());
    if (!mounted) return;
    setState(() {
      _status = status;
      _loading = false;
    });
  }

  Future<void> _signIn() async {
    setState(() => _busy = true);
    try {
      final needsCode = await ui.run(
        () => ui.api.signInFirefoxVpn(_email.text, _password.text),
      );
      if (!mounted || needsCode == null) return;
      _password.clear();
      setState(() {
        _passwordVisible = false;
        _message = needsCode
            ? ui.strings.get('mozillaVpnTwoFactorHelp')
            : ui.strings.get('mozillaVpnSignedIn');
      });
      await _load();
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _verifyCode() async {
    setState(() => _busy = true);
    try {
      final stillNeedsCode = await ui.run(
        () => ui.api.submitFirefoxVpnCode(_code.text),
      );
      if (!mounted || stillNeedsCode == null) return;
      _code.clear();
      setState(
        () => _message = stillNeedsCode
            ? ui.strings.get('mozillaVpnTwoFactorHelp')
            : ui.strings.get('mozillaVpnSignedIn'),
      );
      await _load();
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _signOut() async {
    setState(() => _busy = true);
    try {
      final signedOut = await ui.run(() => ui.api.signOutFirefoxVpn());
      if (!mounted || signedOut != true) return;
      _code.clear();
      _password.clear();
      setState(() {
        _message = null;
        _passwordVisible = false;
      });
      await _load();
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _loadLocations() async {
    setState(() => _busy = true);
    try {
      final locations = await ui.run(() => ui.api.loadFirefoxVpnLocations());
      if (!mounted || locations == null) return;
      await _load();
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _selectLocation(String code) async {
    setState(() => _busy = true);
    try {
      final saved = await ui.run(() => ui.api.selectFirefoxVpnLocation(code));
      if (!mounted || saved != true) return;
      await _load();
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _toggleConnection(bool connected) async {
    setState(() => _busy = true);
    try {
      if (connected) {
        await ui.run(() => ui.api.disconnect());
      } else {
        await ui.run(() => ui.api.connectFirefoxVpn());
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final copy = ui.strings;
    final colors = Theme.of(context).colorScheme;
    final status = _status;
    final signedIn = status?.hasAccount == true;
    final needsCode = status?.needsTwoFactor == true;
    final selectedCode = status?.selectedCountryCode ?? '';
    final locationCodes =
        status?.locations.map((item) => item.code).toSet() ?? {};
    final dropdownValue = locationCodes.contains(selectedCode)
        ? selectedCode
        : null;
    final firefoxConnected =
        ui.state.connected && ui.state.connectedNode?.protocol == 'firefox-vpn';
    final vpnBusy =
        ui.state.connecting || (ui.state.connected && !firefoxConnected);

    return EmberCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  copy.get('mozillaVpnTitle'),
                  style: Theme.of(context).textTheme.titleMedium,
                ),
              ),
              EmberHelpButton(
                title: copy.get('mozillaVpnTitle'),
                message:
                    '${copy.get('mozillaVpnHelp')}\n\n${copy.get('mozillaVpnNoRelay')}',
                tooltip: copy.get('moreInfo'),
                confirmLabel: copy.get('gotIt'),
              ),
            ],
          ),
          if (_loading) ...[
            const SizedBox(height: 12),
            const LinearProgressIndicator(),
          ] else if (signedIn) ...[
            const SizedBox(height: 14),
            Text(copy.get('mozillaVpnSignedIn')),
            const SizedBox(height: 12),
            if (status!.locations.isEmpty)
              OutlinedButton.icon(
                onPressed: _busy ? null : _loadLocations,
                icon: _busy
                    ? const SizedBox.square(
                        dimension: 18,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      )
                    : const SolarIcon('refresh'),
                label: Text(copy.get('mozillaVpnRefreshLocations')),
              )
            else
              DropdownButtonFormField<String>(
                initialValue: dropdownValue,
                decoration: InputDecoration(
                  labelText: copy.get('mozillaVpnLocations'),
                ),
                items: [
                  for (final location in status.locations)
                    DropdownMenuItem(
                      value: location.code,
                      child: Text('${location.name} · ${location.serverCount}'),
                    ),
                ],
                onChanged: _busy || vpnBusy
                    ? null
                    : (code) {
                        if (code != null) _selectLocation(code);
                      },
              ),
            const SizedBox(height: 10),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                if (status.locations.isNotEmpty)
                  OutlinedButton.icon(
                    onPressed: _busy ? null : _loadLocations,
                    icon: _busy
                        ? const SizedBox.square(
                            dimension: 18,
                            child: CircularProgressIndicator(strokeWidth: 2),
                          )
                        : const SolarIcon('refresh'),
                    label: Text(copy.get('mozillaVpnRefreshLocations')),
                  ),
                FilledButton.icon(
                  onPressed: _busy || vpnBusy
                      ? null
                      : () => _toggleConnection(firefoxConnected),
                  icon: _busy
                      ? const SizedBox.square(
                          dimension: 18,
                          child: CircularProgressIndicator(strokeWidth: 2),
                        )
                      : SolarIcon(
                          firefoxConnected ? 'close' : 'power',
                          color: colors.onPrimary,
                        ),
                  label: Text(
                    copy.get(
                      firefoxConnected
                          ? 'mozillaVpnDisconnect'
                          : 'mozillaVpnConnect',
                    ),
                  ),
                ),
                TextButton.icon(
                  onPressed: _busy || firefoxConnected ? null : _signOut,
                  icon: const SolarIcon('logout'),
                  label: Text(copy.get('mozillaVpnSignOut')),
                ),
              ],
            ),
            if (vpnBusy && ui.state.progress != null) ...[
              const SizedBox(height: 10),
              Row(
                children: [
                  const SizedBox.square(
                    dimension: 16,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  ),
                  const SizedBox(width: 8),
                  Expanded(child: Text(ui.state.progress!)),
                ],
              ),
            ],
            if (ui.state.connected && !firefoxConnected) ...[
              const SizedBox(height: 8),
              Text(
                copy.get('mozillaVpnBusy'),
                style: Theme.of(context).textTheme.bodySmall,
              ),
            ],
          ] else if (needsCode) ...[
            const SizedBox(height: 14),
            Text(copy.get('mozillaVpnTwoFactorHelp')),
            const SizedBox(height: 10),
            TextField(
              controller: _code,
              enabled: !_busy,
              onChanged: (_) => setState(() {}),
              keyboardType: TextInputType.number,
              textInputAction: TextInputAction.done,
              decoration: InputDecoration(
                labelText: copy.get('mozillaVpnCode'),
                border: const OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 10),
            FilledButton.icon(
              onPressed: _busy || _code.text.trim().isEmpty
                  ? null
                  : _verifyCode,
              icon: _busy
                  ? const SizedBox.square(
                      dimension: 18,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    )
                  : SolarIcon('check_circle', color: colors.onPrimary),
              label: Text(copy.get('mozillaVpnVerify')),
            ),
          ] else ...[
            const SizedBox(height: 14),
            TextField(
              controller: _email,
              enabled: !_busy,
              onChanged: (_) => setState(() {}),
              keyboardType: TextInputType.emailAddress,
              textInputAction: TextInputAction.next,
              autocorrect: false,
              decoration: InputDecoration(
                labelText: copy.get('mozillaVpnEmail'),
                border: const OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 10),
            TextField(
              controller: _password,
              enabled: !_busy,
              onChanged: (_) => setState(() {}),
              obscureText: !_passwordVisible,
              autocorrect: false,
              enableSuggestions: false,
              textInputAction: TextInputAction.done,
              decoration: InputDecoration(
                labelText: copy.get('mozillaVpnPassword'),
                border: const OutlineInputBorder(),
                suffixIcon: IconButton(
                  tooltip: copy.get(
                    _passwordVisible ? 'hidePassword' : 'showPassword',
                  ),
                  onPressed: () =>
                      setState(() => _passwordVisible = !_passwordVisible),
                  icon: SolarIcon(_passwordVisible ? 'eye_closed' : 'eye'),
                ),
              ),
            ),
            const SizedBox(height: 10),
            FilledButton.icon(
              onPressed:
                  _busy || _email.text.trim().isEmpty || _password.text.isEmpty
                  ? null
                  : _signIn,
              icon: _busy
                  ? const SizedBox.square(
                      dimension: 18,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    )
                  : SolarIcon('global', color: colors.onPrimary),
              label: Text(copy.get('mozillaVpnSignIn')),
            ),
          ],
          if (_message != null) ...[
            const SizedBox(height: 10),
            Text(_message!, style: Theme.of(context).textTheme.bodySmall),
          ],
        ],
      ),
    );
  }
}
