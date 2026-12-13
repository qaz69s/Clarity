import 'dart:math';

import 'package:fl_clash/common/common.dart';
import 'package:fl_clash/enum/enum.dart';
import 'package:fl_clash/models/models.dart';
import 'package:fl_clash/providers/providers.dart';
import 'package:fl_clash/ui/icons/icons.dart';
import 'package:fl_clash/widgets/widgets.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'common.dart';
import 'list.dart';
import 'tab.dart';

const _tileInset = 10.0;
const _tileButtonInset = 4.0;
const _tileMinWidth = 168.0;

/// Small cards: every group as a compact tile, two to a row on a phone, with
/// its icon, the proxy in use and that proxy's delay. A tap opens the group's
/// proxies in a sheet instead of unfolding it in place.
class ProxiesGridView extends ConsumerStatefulWidget {
  const ProxiesGridView({super.key});

  @override
  ConsumerState<ProxiesGridView> createState() => _ProxiesGridViewState();
}

class _ProxiesGridViewState extends ConsumerState<ProxiesGridView> {
  late final ScrollController _controller;

  @override
  void initState() {
    super.initState();
    _controller = sheetScrollController(context);
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final appLocalizations = context.appLocalizations;
    final groups = ref.watch(
      proxiesListStateProvider.select((state) => state.groups),
    );
    ref.watch(themeSettingProvider.select((state) => state.textScale));
    final viewMode = ref.watch(viewModeProvider);
    final isSearching = ref.watch(
      queryProvider(
        QueryTag.proxies,
      ).select((query) => SearchQuery(query).isNotEmpty),
    );
    return NullStatusSwitcher(
      isEmpty: groups.isEmpty,
      isSearching: isSearching,
      nullStatus: NullStatus(
        illustration: NullStatusIllustration.proxies,
        label: appLocalizations.nullTip(appLocalizations.proxies),
      ),
      child: WidthBuilder(
        builder: (_, maxWidth) {
          final gap = cardSpacingOf(context, viewMode);
          final margin = context.listInsets.margin;
          final width = max(maxWidth - margin * 2, 0.0);
          final columns = max(
            2,
            ((width + gap) / (_tileMinWidth + gap)).floor(),
          );
          return Scrollbar(
            controller: _controller,
            thumbVisibility: true,
            child: CustomScrollView(
              controller: _controller,
              slivers: [
                PinnedHeaderSliver(
                  child: SizedBox(height: context.contentTopPadding),
                ),
                SliverPadding(
                  padding: EdgeInsets.symmetric(horizontal: margin),
                  sliver: SliverGrid(
                    gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
                      crossAxisCount: columns,
                      mainAxisSpacing: gap,
                      crossAxisSpacing: gap,
                      mainAxisExtent: listHeaderHeight,
                    ),
                    delegate: SliverChildBuilderDelegate(
                      (_, index) {
                        final group = groups[index];
                        return RepaintBoundary(
                          key: ValueKey(group.name),
                          child: _GroupTile(group: group),
                        );
                      },
                      childCount: groups.length,
                      addAutomaticKeepAlives: false,
                      addRepaintBoundaries: false,
                      findChildIndexCallback: (key) {
                        if (key case ValueKey<String>(:final value)) {
                          final index = groups.indexWhere(
                            (group) => group.name == value,
                          );
                          return index >= 0 ? index : null;
                        }
                        return null;
                      },
                    ),
                  ),
                ),
                SliverToBoxAdapter(
                  child: SizedBox(height: 16 + context.bottomInset),
                ),
              ],
            ),
          );
        },
      ),
    );
  }
}

class _GroupTile extends ConsumerWidget {
  const _GroupTile({required this.group});

  final Group group;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final groupName = group.name;
    final colorScheme = context.colorScheme;
    final radius = AppCorner.xl.ap(context);
    final level = context.raisedSurfaceLevel;
    return DecoratedBox(
      decoration: ShapeDecoration(
        color: level.colorOf(colorScheme),
        shape: AppShape.all(radius),
      ),
      child: Padding(
        padding: const EdgeInsets.all(_tileButtonInset),
        child: SurfaceScope(
          level: SurfaceLevel.values[level.index - 1],
          child: Card(
            enterAnimated: false,
            radius: radius - _tileButtonInset,
            fill: const Color(0x00000000),
            onPressed: () => showProxyGroupSheet(context, groupName),
            child: Padding(
              padding: const EdgeInsets.all(_tileInset - _tileButtonInset),
              child: Row(
                children: [
                  ProxyGroupIcon(src: group.icon, name: groupName),
                  Expanded(
                    child: Column(
                      mainAxisSize: MainAxisSize.min,
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        EmojiText(
                          groupName,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: AppTextStyle.callout.of(
                            context,
                            emphasized: true,
                          ),
                        ),
                        const SizedBox(height: 2),
                        Flexible(
                          child: _TileSubtitle(
                            groupName: groupName,
                            testUrl: group.testUrl,
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// The proxy in use and, on the right, its delay in the colors the proxy
/// cards use. Watches only this group, so a delay test elsewhere leaves it be.
class _TileSubtitle extends ConsumerWidget {
  const _TileSubtitle({required this.groupName, required this.testUrl});

  final String groupName;
  final String? testUrl;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final proxyName = ref
        .watch(selectedProxyNameProvider(groupName))
        .takeFirstValid([]);
    final delay = ref.watch(
      delayProvider(proxyName: groupName, testUrl: testUrl),
    );
    final style = AppTextStyle.caption1.of(context, emphasized: true);
    return Row(
      children: [
        Expanded(
          child: EmojiText(
            proxyName,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: style.toLight,
          ),
        ),
        if (delay != null) ...[
          const SizedBox(width: 6),
          AnimatedSwitcher(
            duration: const Duration(milliseconds: 200),
            child: Text(
              delay > 0
                  ? '$delay'
                  : delayFailureText(delay, context.appLocalizations),
              key: ValueKey(delay),
              maxLines: 1,
              style: style.copyWith(
                color: context.colorScheme.delayColor(delay),
              ),
            ),
          ),
        ],
      ],
    );
  }
}

Future<void> showProxyGroupSheet(BuildContext context, String groupName) {
  return showNestedSheet<void>(
    context,
    builder: (_) => _ProxyGroupSheet(groupName: groupName),
  );
}

class _ProxyGroupSheet extends ConsumerStatefulWidget {
  const _ProxyGroupSheet({required this.groupName});

  final String groupName;

  @override
  ConsumerState<_ProxyGroupSheet> createState() => _ProxyGroupSheetState();
}

class _ProxyGroupSheetState extends ConsumerState<_ProxyGroupSheet> {
  late final ScrollController _controller;

  @override
  void initState() {
    super.initState();
    _controller = sheetScrollController(context);
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final groupName = widget.groupName;
    final group = ref.watch(
      proxiesListStateProvider.select(
        (state) => state.groups.getGroup(groupName),
      ),
    );
    final cardType = ref.watch(
      proxiesListStateProvider.select((state) => state.proxyCardType),
    );
    final layout = ref.watch(
      proxiesStyleSettingProvider.select((state) => state.layout),
    );
    final isDelayTesting = ref.watch(
      delayTestingGroupsProvider.select((state) => state.contains(groupName)),
    );
    return Scaffold(
      title: groupName,
      actions: [
        AppBarActionButton(
          data: IconButtonData(
            glyph: AppGlyphs.bolt,
            tooltip: context.appLocalizations.delayTest,
            isLoading: isDelayTesting,
            onPressed: () => ref
                .read(proxiesActionProvider.notifier)
                .delayTestPageGroup(groupName),
          ),
        ),
      ],
      body: group == null
          ? const SizedBox.shrink()
          : WidthBuilder(
              builder: (_, maxWidth) => ProxyGroupView(
                group: group,
                controller: _controller,
                columns: getProxiesColumns(
                  max(maxWidth - context.listInsets.margin * 2, 0),
                  layout,
                ),
                cardType: cardType,
              ),
            ),
    );
  }
}
