import 'dart:math';

import 'package:fl_clash/common/common.dart';
import 'package:fl_clash/enum/enum.dart';
import 'package:fl_clash/models/models.dart';
import 'package:fl_clash/providers/providers.dart';
import 'package:fl_clash/state.dart';
import 'package:fl_clash/widgets/widgets.dart';
import 'package:flutter/physics.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'card.dart' show selectGroupProxy;
import 'common.dart';
import 'list.dart';

const _tileInset = 10.0;

/// Clarity's tiles sit at 66dp or more; ours pad the text a little taller.
double get _tileHeight => max(listHeaderHeight + 14, 72.0);

/// The close spring is critically damped and creeps over its last pixel for a
/// long time; hand back as soon as it is visually on the card, so the next
/// tap is never swallowed by a popover that only looks closed.
final _closeTolerance = Tolerance(distance: 0.004, velocity: 0.05);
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
  final _pageKey = GlobalKey();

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
          // While a group's popover is open the page recedes a little behind
          // it. Always a Transform, so the scroll view keeps its state.
          return ValueListenableBuilder<double>(
            key: _pageKey,
            valueListenable: _PxPop.pageScale,
            builder: (_, scale, child) =>
                Transform.scale(scale: scale, child: child),
            child: Scrollbar(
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
                      mainAxisExtent: _tileHeight,
                    ),
                    delegate: SliverChildBuilderDelegate(
                      (_, index) {
                        final group = groups[index];
                        return RepaintBoundary(
                          key: ValueKey(group.name),
                          child: _GroupTile(group: group, pageKey: _pageKey),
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
            ),
          );
        },
      ),
    );
  }
}

/// What is open over the grid right now, shared by the tiles, the page and
/// the popover. A tile hides while its own group's popover is up: the panel
/// draws exactly where the tile was, so the two never show at once.
abstract final class _PxPop {
  static final active = ValueNotifier<String?>(null);

  /// The page behind an open popover recedes to this scale.
  static final pageScale = ValueNotifier<double>(1);
}

const _recede = 0.035;

/// A small card: icon, group name, and the proxy in use with its delay.
/// A press shrinks it a touch; a tap grows the card itself into the group's
/// popover (a container transform), rather than opening a separate sheet.
class _GroupTile extends ConsumerStatefulWidget {
  const _GroupTile({required this.group, required this.pageKey});

  final Group group;
  final GlobalKey pageKey;

  @override
  ConsumerState<_GroupTile> createState() => _GroupTileState();
}

class _GroupTileState extends ConsumerState<_GroupTile> {
  bool _pressed = false;

  void _setPressed(bool pressed) {
    if (_pressed != pressed) {
      setState(() => _pressed = pressed);
    }
  }

  void _open(Color surface, SurfaceLevel level, double radius) {
    if (_PxPop.active.value != null) {
      return;
    }
    // The outer box: not scaled by the press, so this is the card at rest.
    final box = context.findRenderObject();
    if (box is! RenderBox || !box.hasSize) {
      return;
    }
    final origin = box.localToGlobal(Offset.zero) & box.size;
    final page = widget.pageKey.currentContext?.findRenderObject();
    final pageCenter = page is RenderBox && page.hasSize
        ? page.localToGlobal(page.size.center(Offset.zero))
        : origin.center;
    final groupName = widget.group.name;
    _PxPop.active.value = groupName;
    Navigator.of(context, rootNavigator: true).push(
      PageRouteBuilder<void>(
        opaque: false,
        transitionDuration: Duration.zero,
        reverseTransitionDuration: Duration.zero,
        pageBuilder: (_, _, _) => _GroupPopover(
          groupName: groupName,
          origin: origin,
          pageCenter: pageCenter,
          surface: surface,
          level: level,
          radius: radius,
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final group = widget.group;
    final colorScheme = context.colorScheme;
    final radius = AppCorner.xl.ap(context);
    final level = context.raisedSurfaceLevel;
    final surface = level.colorOf(colorScheme);
    final inner = SurfaceLevel.values[level.index - 1];
    return ValueListenableBuilder<String?>(
      valueListenable: _PxPop.active,
      builder: (_, active, child) =>
          Opacity(opacity: active == group.name ? 0 : 1, child: child),
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTapDown: (_) => _setPressed(true),
        onTapCancel: () => _setPressed(false),
        onTapUp: (_) {
          _setPressed(false);
          _open(surface, inner, radius);
        },
        child: AnimatedScale(
          scale: _pressed ? 0.96 : 1,
          duration: Duration(milliseconds: _pressed ? 140 : 160),
          curve: Curves.easeOut,
          child: DecoratedBox(
            decoration: ShapeDecoration(
              color: surface,
              shape: AppShape.all(radius),
            ),
            child: SurfaceScope(
              level: inner,
              child: _GroupTileFace(group: group),
            ),
          ),
        ),
      ),
    );
  }
}

/// The card's contents. The popover's header is this same widget at the
/// same height, so when the panel settles back the text lands on the card's
/// own pixels.
class _GroupTileFace extends StatelessWidget {
  const _GroupTileFace({required this.group, this.delayOpacity});

  final Group group;
  final Animation<double>? delayOpacity;

  @override
  Widget build(BuildContext context) {
    final groupName = group.name;
    return Padding(
      padding: const EdgeInsets.all(_tileInset),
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
                  style: AppTextStyle.callout.of(context, emphasized: true),
                ),
                const SizedBox(height: 2),
                Flexible(
                  child: _TileSubtitle(
                    groupName: groupName,
                    testUrl: group.testUrl,
                    delayOpacity: delayOpacity,
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

/// The proxy in use and, on the right, its delay in the colors the proxy
/// cards use. Watches only this group, so a delay test elsewhere leaves it be.
class _TileSubtitle extends ConsumerWidget {
  const _TileSubtitle({
    required this.groupName,
    required this.testUrl,
    this.delayOpacity,
  });

  final String groupName;
  final String? testUrl;

  /// The popover's header fades this number out as its delay pill fades in.
  final Animation<double>? delayOpacity;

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
          FadeTransition(
            opacity: delayOpacity ?? kAlwaysCompleteAnimation,
            child: AnimatedSwitcher(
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
          ),
        ],
      ],
    );
  }
}

// ---------------------------------------------------------------------------
// Group popover: the tapped card grows into a floating panel of the group's
// proxies while the page dims and recedes; closing shrinks it back onto the
// card. Every frame only repaints and re-transforms: nothing is rebuilt or
// re-laid out except the header's name, whose width widens with the panel.
// ---------------------------------------------------------------------------

/// Opens with a slight overshoot and settles; closes with none. Springs keep
/// their velocity when reversed half way, so a quick close never stalls.
final _openSpring = SpringDescription.withDampingRatio(
  mass: 1,
  stiffness: 340,
  ratio: 0.84,
);
final _closeSpring = SpringDescription.withDampingRatio(
  mass: 1,
  stiffness: 460,
  ratio: 1,
);
final _depthSpring = SpringDescription.withDampingRatio(
  mass: 1,
  stiffness: 260,
  ratio: 1,
);

const _panelRadius = 26.0;
const _nodeGap = 8.0;
const _nodePadH = 10.0;
const _nodePadV = 9.0;
const _listPadH = 12.0;
const _listPadBottom = 14.0;
const _pillReserve = 72.0;

double _ease(double t) {
  final x = t.clamp(0.0, 1.0);
  return x * x * (3 - 2 * x);
}

double _mix(double a, double b, double t) => a + (b - a) * t;

Rect _mixRect(Rect a, Rect b, double t) => Rect.fromLTRB(
  _mix(a.left, b.left, t),
  _mix(a.top, b.top, t),
  _mix(a.right, b.right, t),
  _mix(a.bottom, b.bottom, t),
);

Rect _scaleRect(Rect r, double s, Offset c) => s == 1
    ? r
    : Rect.fromLTRB(
        c.dx + (r.left - c.dx) * s,
        c.dy + (r.top - c.dy) * s,
        c.dx + (r.right - c.dx) * s,
        c.dy + (r.bottom - c.dy) * s,
      );

/// A value read from [parent] on every frame, for transitions that should
/// follow the panel without rebuilding.
class _Mapped extends Animation<double>
    with AnimationWithParentMixin<double> {
  _Mapped(this.parent, this.read);

  @override
  final Animation<double> parent;
  final double Function() read;

  @override
  double get value => read();
}

class _GroupPopover extends ConsumerStatefulWidget {
  const _GroupPopover({
    required this.groupName,
    required this.origin,
    required this.pageCenter,
    required this.surface,
    required this.level,
    required this.radius,
  });

  final String groupName;
  final Rect origin;
  final Offset pageCenter;
  final Color surface;
  final SurfaceLevel level;
  final double radius;

  @override
  ConsumerState<_GroupPopover> createState() => _GroupPopoverState();
}

class _GroupPopoverState extends ConsumerState<_GroupPopover>
    with TickerProviderStateMixin {
  /// 0 is the card, 1 the panel; may pass 1 briefly while settling.
  late final AnimationController _prog = AnimationController.unbounded(
    vsync: this,
  );

  /// Dim and recede, apart from the geometry so it can run softer.
  late final AnimationController _depth = AnimationController.unbounded(
    vsync: this,
  );
  late final Listenable _tick = Listenable.merge([_prog, _depth]);

  bool _closing = false;
  bool _done = false;
  double _closeDepth = 1;
  double _closeProg = 1;

  // Geometry, fixed for a build; only progress and page scale move.
  Rect _tgt = Rect.zero;
  bool _fromRight = false;

  double get _t => _prog.value;

  /// While closing, depth follows the geometry so the panel, the content and
  /// the scrim all reach zero on the same frame.
  double get _depthNow => _closing
      ? (_closeDepth * (_prog.value / _closeProg)).clamp(0.0, 1.0)
      : _depth.value.clamp(0.0, 1.0);

  double get _pageScale => 1 - _recede * _depthNow;

  /// The card where it is on screen right now, the page receding under it,
  /// so at progress 0 the panel lies exactly on it.
  Rect get _src =>
      _scaleRect(widget.origin, _pageScale, widget.pageCenter);

  Rect _cur(double t) => _mixRect(_src, _tgt, max(t, 0));

  double _rad(double t) =>
      _mix(widget.radius * _pageScale, _panelRadius, t.clamp(0.0, 1.0));

  /// How far the content block is shifted: it is anchored on the card's side
  /// and only uncovered outward, never slid sideways.
  double _contentDx(Rect r) =>
      _fromRight ? r.right - _tgt.right : r.left - _tgt.left;

  @override
  void initState() {
    super.initState();
    _tick.addListener(_syncPage);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || _closing) {
        return;
      }
      if (MediaQuery.disableAnimationsOf(context)) {
        _depth.value = 1;
        _prog.value = 1;
        return;
      }
      _depth.animateWith(SpringSimulation(_depthSpring, 0, 1, 0));
      _prog.animateWith(SpringSimulation(_openSpring, 0, 1, 0));
    });
  }

  void _syncPage() {
    _PxPop.pageScale.value = _pageScale;
  }

  Future<void> _close() async {
    if (_closing || _done) {
      return;
    }
    _closeDepth = _depth.value.clamp(0.0, 1.0);
    _closeProg = max(_prog.value, 0.0001);
    _depth.stop();
    setState(() => _closing = true);
    if (MediaQuery.disableAnimationsOf(context)) {
      _prog.value = 0;
    } else {
      await _prog.animateWith(
        SpringSimulation(
          _closeSpring,
          _prog.value,
          0,
          _prog.velocity,
          tolerance: _closeTolerance,
        ),
      );
    }
    if (!mounted) {
      return;
    }
    // Fully settled on the card: hand back in one frame.
    _prog.value = 0;
    _PxPop.active.value = null;
    _PxPop.pageScale.value = 1;
    setState(() => _done = true);
    Navigator.of(context).pop();
  }

  @override
  void dispose() {
    _tick.removeListener(_syncPage);
    if (_PxPop.active.value == widget.groupName) {
      _PxPop.active.value = null;
    }
    _PxPop.pageScale.value = 1;
    _prog.dispose();
    _depth.dispose();
    super.dispose();
  }

  /// Proxy cards: wait for the frame to grow past half, then fade in with a
  /// small stagger, rise and scale up; on close, fade out and draw toward the
  /// header before the shrinking frame can cut them in half.
  double _nodeK(int index) {
    final t = _prog.value;
    if (_closing) {
      return _ease((t - 0.62) / 0.3);
    }
    final stagger = 0.03 * min(index, 8);
    return _ease((t - 0.38 - stagger) / 0.42);
  }

  @override
  Widget build(BuildContext context) {
    if (_done) {
      return const SizedBox.shrink();
    }
    final groupName = widget.groupName;
    final group = ref.watch(
      proxiesListStateProvider.select(
        (state) => state.groups.getGroup(groupName),
      ),
    );
    final proxies = group?.all ?? const <Proxy>[];
    final mediaQuery = MediaQuery.of(context);
    final size = mediaQuery.size;
    final colorScheme = context.colorScheme;
    final dark = colorScheme.brightness == Brightness.dark;
    final pad = context.listInsets.margin;
    final measure = globalState.measure;
    final nodeH =
        _nodePadV * 2 +
        measure.textHeight(AppTextStyle.footnote) * 2 +
        4 +
        measure.textHeight(AppTextStyle.caption1);
    final rows = (proxies.length + 1) ~/ 2;
    final origin = widget.origin;
    final headH = origin.height;
    final listH = proxies.isEmpty
        ? 56.0
        : rows * (nodeH + _nodeGap) - _nodeGap + _listPadBottom;
    final topLimit = mediaQuery.padding.top + pad;
    final bottomLimit = size.height - mediaQuery.padding.bottom - pad;
    final maxH = max(min(size.height * 0.72, bottomLimit - topLimit), 220.0);
    final tH = min(headH + listH, maxH);
    final tW = max(size.width - pad * 2, origin.width);
    // Grow away from the card's corner: left column rightward, right column
    // leftward; upper half downward, lower half upward.
    _fromRight = origin.center.dx > size.width / 2 + 1;
    final growUp = origin.center.dy > (topLimit + bottomLimit) / 2;
    const lip = 6.0;
    final tTop = (growUp ? origin.bottom + lip - tH : origin.top - lip).clamp(
      topLimit,
      max(bottomLimit - tH, topLimit),
    ).toDouble();
    _tgt = Rect.fromLTWH(pad, tTop, tW, tH);
    final fromRight = _fromRight;

    final header = GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: _close,
      child: SizedBox(
        height: headH,
        child: Stack(
          clipBehavior: Clip.none,
          children: [
            // Icon and name ride the panel's left edge; the name's width
            // widens from the card's to the full row, so a long name that
            // was cut short on the card has room once the panel is open.
            Positioned(
              left: 0,
              top: 0,
              bottom: 0,
              child: AnimatedBuilder(
                animation: _tick,
                builder: (_, child) {
                  final r = _cur(_t);
                  final width = _mix(
                    origin.width,
                    max(tW - _pillReserve, origin.width),
                    _t.clamp(0.0, 1.0),
                  );
                  return Transform.translate(
                    offset: Offset(r.left - _tgt.left - _contentDx(r), 0),
                    child: SizedBox(width: width, child: child),
                  );
                },
                child: group == null
                    ? const SizedBox.shrink()
                    : _GroupTileFace(
                        group: group,
                        delayOpacity: _Mapped(
                          _prog,
                          () => 1 - ((_t - 0.25) / 0.5).clamp(0.0, 1.0),
                        ),
                      ),
              ),
            ),
            // The delay pill rides the right edge and fades in as the
            // card's own delay number fades out.
            Positioned(
              right: _tileInset,
              top: 0,
              bottom: 0,
              child: AnimatedBuilder(
                animation: _tick,
                builder: (_, child) {
                  final r = _cur(_t);
                  return Transform.translate(
                    offset: Offset(r.right - _tgt.right - _contentDx(r), 0),
                    child: child,
                  );
                },
                child: FadeTransition(
                  opacity: _Mapped(
                    _prog,
                    () => ((_t - 0.25) / 0.5).clamp(0.0, 1.0),
                  ),
                  child: Center(
                    child: _DelayPill(
                      groupName: groupName,
                      testUrl: group?.testUrl,
                    ),
                  ),
                ),
              ),
            ),
          ],
        ),
      ),
    );

    Widget node(int index) {
      if (index >= proxies.length || group == null) {
        return const SizedBox.shrink();
      }
      final mapped = _Mapped(_prog, () => _nodeK(index));
      return FadeTransition(
        opacity: mapped,
        child: MatrixTransition(
          animation: mapped,
          alignment: Alignment(fromRight ? 1 : -1, -1),
          onTransform: (k) {
            final s = 0.94 + 0.06 * k;
            final dy = (1 - k) * (_closing ? -6.0 : 8.0);
            return Matrix4.diagonal3Values(s, s, 1)..setTranslationRaw(0, dy, 0);
          },
          child: _NodeCard(
            group: group,
            proxy: proxies[index],
          ),
        ),
      );
    }

    final body = proxies.isEmpty
        ? Center(
            child: Text(
              context.appLocalizations.nullTip(
                context.appLocalizations.proxies,
              ),
              style: AppTextStyle.footnote.of(context).toLight,
            ),
          )
        : ListView.builder(
            primary: false,
            padding: const EdgeInsets.fromLTRB(
              _listPadH,
              0,
              _listPadH,
              _listPadBottom - _nodeGap,
            ),
            itemExtent: nodeH + _nodeGap,
            itemCount: rows,
            itemBuilder: (_, row) => Padding(
              padding: const EdgeInsets.only(bottom: _nodeGap),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Expanded(child: node(row * 2)),
                  const SizedBox(width: _nodeGap),
                  Expanded(child: node(row * 2 + 1)),
                ],
              ),
            ),
          );

    final content = SurfaceScope(
      level: widget.level,
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: () {},
        child: SizedBox(
          width: tW,
          height: tH,
          child: Column(
            children: [
              header,
              Expanded(child: body),
            ],
          ),
        ),
      ),
    );

    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) {
          _close();
        }
      },
      child: Stack(
        children: [
          // Scrim, painted straight into its colour (no opacity layer), over
          // the status bar too. A tap outside closes.
          Positioned.fill(
            child: GestureDetector(
              behavior: HitTestBehavior.opaque,
              onTap: _close,
              child: CustomPaint(
                painter: _ScrimPainter(
                  repaint: _tick,
                  alpha: () => (dark ? 0.5 : 0.3) * _ease(_depthNow),
                ),
              ),
            ),
          ),
          // The panel's surface, interpolated from the card to the panel,
          // its corners widening and a soft shadow coming in. Always opaque:
          // a fade would show both it and the card at once and flash.
          Positioned.fill(
            child: IgnorePointer(
              child: CustomPaint(
                painter: _PanelPainter(
                  repaint: _tick,
                  rect: () => _cur(_t),
                  radius: () => _rad(_t),
                  shadow: () => _ease(_t),
                  color: widget.surface,
                  dark: dark,
                ),
              ),
            ),
          ),
          // The content, laid out once at its final size, shifted with the
          // panel's edge and clipped to the panel's current outline, so the
          // header shows from the first frame and nothing peeks past it.
          Positioned(
            left: _tgt.left,
            top: _tgt.top,
            width: tW,
            height: tH,
            child: AnimatedBuilder(
              animation: _tick,
              builder: (_, child) {
                final r = _cur(_t);
                return Transform.translate(
                  offset: Offset(_contentDx(r), r.top - _tgt.top),
                  child: ClipRRect(
                    clipper: _PartClipper(
                      left: fromRight ? tW - r.width : 0,
                      width: r.width,
                      height: r.height,
                      radius: _rad(_t),
                    ),
                    child: child,
                  ),
                );
              },
              child: content,
            ),
          ),
        ],
      ),
    );
  }
}

class _PartClipper extends CustomClipper<RRect> {
  const _PartClipper({
    required this.left,
    required this.width,
    required this.height,
    required this.radius,
  });

  final double left;
  final double width;
  final double height;
  final double radius;

  @override
  RRect getClip(Size size) => RRect.fromLTRBR(
    left,
    0,
    left + max(width, 0),
    max(height, 0),
    Radius.circular(radius),
  );

  @override
  bool shouldReclip(_PartClipper old) =>
      old.left != left ||
      old.width != width ||
      old.height != height ||
      old.radius != radius;
}

class _ScrimPainter extends CustomPainter {
  _ScrimPainter({required Listenable repaint, required this.alpha})
    : super(repaint: repaint);

  final double Function() alpha;

  @override
  void paint(Canvas canvas, Size size) {
    final a = alpha();
    if (a <= 0) {
      return;
    }
    canvas.drawRect(
      Offset.zero & size,
      Paint()..color = const Color(0xFF000000).withValues(alpha: a),
    );
  }

  @override
  bool shouldRepaint(_ScrimPainter old) => false;
}

class _PanelPainter extends CustomPainter {
  _PanelPainter({
    required Listenable repaint,
    required this.rect,
    required this.radius,
    required this.shadow,
    required this.color,
    required this.dark,
  }) : super(repaint: repaint);

  final Rect Function() rect;
  final double Function() radius;
  final double Function() shadow;
  final Color color;
  final bool dark;

  @override
  void paint(Canvas canvas, Size size) {
    final r = rect();
    final corner = Radius.circular(radius());
    final sh = shadow();
    if (sh > 0) {
      canvas.drawRRect(
        RRect.fromRectAndRadius(r.shift(Offset(0, 10 * sh)), corner),
        Paint()..color = const Color(0xFF000000).withValues(alpha: 0.06 * sh),
      );
      canvas.drawRRect(
        RRect.fromRectAndRadius(r.shift(Offset(0, 3 * sh)), corner),
        Paint()..color = const Color(0xFF000000).withValues(alpha: 0.05 * sh),
      );
    }
    final shape = RRect.fromRectAndRadius(r, corner);
    canvas.drawRRect(shape, Paint()..color = color);
    if (dark && sh > 0) {
      canvas.drawRRect(
        shape.deflate(0.5),
        Paint()
          ..style = PaintingStyle.stroke
          ..strokeWidth = 1
          ..color = const Color(0xFFFFFFFF).withValues(alpha: 0.08 * sh),
      );
    }
  }

  @override
  bool shouldRepaint(_PanelPainter old) =>
      old.color != color || old.dark != dark;
}

/// The group's delay in a soft pill; a tap tests the whole group again.
class _DelayPill extends ConsumerWidget {
  const _DelayPill({required this.groupName, required this.testUrl});

  final String groupName;
  final String? testUrl;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final delay = ref.watch(
      delayProvider(proxyName: groupName, testUrl: testUrl),
    );
    final testing = ref.watch(
      delayTestingGroupsProvider.select((state) => state.contains(groupName)),
    );
    final colorScheme = context.colorScheme;
    final color = colorScheme.delayColor(delay) ?? colorScheme.onSurfaceVariant;
    final label = testing
        ? '···'
        : delay == null
        ? '—'
        : delay > 0
        ? '$delay'
        : delayFailureText(delay, context.appLocalizations);
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: testing
          ? null
          : () => ref
                .read(proxiesActionProvider.notifier)
                .delayTestPageGroup(groupName),
      child: AnimatedContainer(
        duration: const Duration(milliseconds: 220),
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
        decoration: ShapeDecoration(
          color: color.withValues(alpha: 0.14),
          shape: AppShape.all(10),
        ),
        child: AnimatedSwitcher(
          duration: const Duration(milliseconds: 200),
          child: Text(
            label,
            key: ValueKey(label),
            maxLines: 1,
            style: AppTextStyle.caption1
                .of(context, emphasized: true)
                .copyWith(color: color),
          ),
        ),
      ),
    );
  }
}

/// A proxy in the popover: name, type and delay; the one in use takes a
/// tinted fill and an outline that cross over together in 220 ms.
class _NodeCard extends ConsumerStatefulWidget {
  const _NodeCard({required this.group, required this.proxy});

  final Group group;
  final Proxy proxy;

  @override
  ConsumerState<_NodeCard> createState() => _NodeCardState();
}

class _NodeCardState extends ConsumerState<_NodeCard> {
  bool _pressed = false;

  void _setPressed(bool pressed) {
    if (_pressed != pressed) {
      setState(() => _pressed = pressed);
    }
  }

  @override
  Widget build(BuildContext context) {
    final group = widget.group;
    final proxy = widget.proxy;
    final groupName = group.name;
    final inUse = ref.watch(
      selectedProxyNameProvider(
        groupName,
      ).select((name) => name == proxy.name),
    );
    final delay = ref.watch(
      delayProvider(proxyName: proxy.name, testUrl: group.testUrl),
    );
    final colorScheme = context.colorScheme;
    final dark = colorScheme.brightness == Brightness.dark;
    final off = colorScheme.onSurface.withValues(alpha: dark ? 0.08 : 0.05);
    final on = colorScheme.primary.withValues(alpha: dark ? 0.22 : 0.12);
    final stroke = colorScheme.primary;
    final small = AppTextStyle.caption1.of(context);
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTapDown: (_) => _setPressed(true),
      onTapCancel: () => _setPressed(false),
      onTapUp: (_) {
        _setPressed(false);
        selectGroupProxy(
          ref,
          groupName: groupName,
          groupType: group.type,
          proxyName: proxy.name,
        );
      },
      onLongPress: () => ref
          .read(proxiesActionProvider.notifier)
          .proxyDelayTest(proxy, group.testUrl),
      child: AnimatedScale(
        scale: _pressed ? 0.965 : 1,
        duration: Duration(milliseconds: _pressed ? 140 : 160),
        curve: Curves.easeOut,
        child: TweenAnimationBuilder<double>(
          tween: Tween(end: inUse ? 1 : 0),
          duration: const Duration(milliseconds: 220),
          curve: Curves.easeOutCubic,
          builder: (_, k, child) => CustomPaint(
            painter: _NodePainter(k: k, off: off, on: on, stroke: stroke),
            child: child,
          ),
          child: Padding(
            padding: const EdgeInsets.symmetric(
              horizontal: _nodePadH,
              vertical: _nodePadV,
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                EmojiText(
                  proxy.name,
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                  style: AppTextStyle.footnote.of(context, emphasized: inUse),
                ),
                const Spacer(),
                // Type and delay sit on the bottom line, so cards in a row
                // line up whether their names take one line or two.
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        proxy.type,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: small.toLight,
                      ),
                    ),
                    AnimatedSwitcher(
                      duration: const Duration(milliseconds: 200),
                      child: Text(
                        delay == null
                            ? '—'
                            : delay > 0
                            ? '$delay'
                            : delayFailureText(delay, context.appLocalizations),
                        key: ValueKey(delay),
                        maxLines: 1,
                        style: AppTextStyle.caption1
                            .of(context, emphasized: true)
                            .copyWith(
                              color:
                                  colorScheme.delayColor(delay) ??
                                  colorScheme.onSurfaceVariant,
                            ),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _NodePainter extends CustomPainter {
  const _NodePainter({
    required this.k,
    required this.off,
    required this.on,
    required this.stroke,
  });

  final double k;
  final Color off;
  final Color on;
  final Color stroke;

  static const _radius = 14.0;
  static const _strokeWidth = 1.5;

  @override
  void paint(Canvas canvas, Size size) {
    final rect = Offset.zero & size;
    final rrect = RRect.fromRectAndRadius(rect, const Radius.circular(_radius));
    canvas.drawRRect(rrect, Paint()..color = Color.lerp(off, on, k)!);
    if (k > 0) {
      canvas.drawRRect(
        rrect.deflate(_strokeWidth / 2),
        Paint()
          ..style = PaintingStyle.stroke
          ..strokeWidth = _strokeWidth
          ..color = stroke.withValues(alpha: stroke.a * k),
      );
    }
  }

  @override
  bool shouldRepaint(_NodePainter old) =>
      old.k != k || old.off != off || old.on != on || old.stroke != stroke;
}

