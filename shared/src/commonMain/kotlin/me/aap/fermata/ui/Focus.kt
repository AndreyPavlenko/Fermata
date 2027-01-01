package me.aap.fermata.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.RippleDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositeKeyHashCode
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.currentCompositeKeyHashCode
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusRequesterModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.requestFocus
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.TraversableNode.Companion.TraverseDescendantsAction
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.invalidateLayer
import androidx.compose.ui.node.invalidatePlacement
import androidx.compose.ui.node.traverseDescendants
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntryDecorator

private val noRing = RippleConfiguration(RippleConfiguration.Focus.InsetRing(Color.Transparent, Color.Transparent))

/**
 * The mode and the focus indication of all clickables: an inset ring, visible in keyboard mode only. The ripple selects
 * the indication when it gets the focus, which may be before the mode changes, but reads the colors on each draw.
 */
val KeyboardModeState.locals: Array<ProvidedValue<*>>
	get() =
		arrayOf(
			LocalKeyboardMode provides this,
			LocalRippleThemeConfiguration provides RippleDefaults.InsetFocusRingThemeConfiguration,
			LocalRippleConfiguration provides if (active) RippleConfiguration() else noRing
		)

/**
 * The last focused item with a [focusRing] in a [FocusRoot]: its [key] in the composition and its [index] among the
 * items with the same key, as those of a loop have. Saved, as a [focusRestorer] forgets its child when the screen
 * leaves the composition, and does not see items of nested groups.
 */
private class FocusMemory(var key: CompositeKeyHashCode? = null, var index: Int = -1) {
	var root: FocusRootNode? = null

	private fun items() = buildList {
		root?.takeIf { it.isAttached }?.traverseDescendants(FocusRingNode::class) {
			if ((it as FocusRingNode).key == key) add(it)
			TraverseDescendantsAction.ContinueTraversal
		}
	}

	fun save(item: FocusRingNode) {
		key = item.key
		index = items().indexOf(item)
	}

	fun restore() = items().getOrNull(index)?.requestFocus() == true

	companion object {
		val saver = listSaver<FocusMemory, Any?>({ listOf(it.key, it.index) }) {
			FocusMemory(it[0] as CompositeKeyHashCode?, it[1] as Int)
		}
	}
}

private data class FocusRootElement(val memory: FocusMemory) : ModifierNodeElement<FocusRootNode>() {
	override fun create() = FocusRootNode(memory)

	override fun update(node: FocusRootNode) {
		node.memory = memory
		memory.root = node
	}
}

private class FocusRootNode(var memory: FocusMemory) :
	Modifier.Node(),
	TraversableNode {
	override val traverseKey get() = FocusRootNode::class

	override fun onAttach() {
		memory.root = this
	}
}

/** Screen focus scope: restores the last focused child and takes focus on enter in keyboard mode. */
@Composable
fun FocusRoot(content: @Composable () -> Unit) {
	val focus = remember { FocusRequester() }
	val memory = rememberSaveable(saver = FocusMemory.saver) { FocusMemory() }
	var inside by remember { mutableStateOf(false) }
	// Requesting focus of a group already holding it would move focus to its enter child.
	val enter =
		remember {
			{ d: FocusDirection ->
				!inside &&
					(
						(d == FocusDirection.Enter && (memory.restore() || focus.restoreFocusedChild())) ||
							focus.requestFocus(d)
						)
			}
		}
	val keyboard = LocalKeyboardMode.current.active
	val roots = LocalKeyHost.current.focusRoots
	DisposableEffect(enter) {
		roots += enter
		onDispose { roots -= enter }
	}
	LaunchedEffect(keyboard) {
		if (keyboard) {
			// Lazy lists and the like compose their items in the layout.
			withFrameNanos {}
			val _ = enter(FocusDirection.Enter)
		}
	}
	Box(
		Modifier
			.then(FocusRootElement(memory))
			.onFocusChanged { inside = it.hasFocus }
			.focusRequester(focus)
			.focusProperties {
				val restore = onEnter
				// The restorer would also replace an item requested from outside, e.g. play of the shown video controls.
				onEnter = { if (requestedFocusDirection != FocusDirection.Enter) restore() }
			}.focusRestorer()
			.focusGroup()
	) {
		content()
	}
}

fun <T : Any> focusRootDecorator() = NavEntryDecorator<T> { FocusRoot { it.Content() } }

/**
 * Keyboard-mode focus indicator: a 2.5dp `primary` [shape] outline plus a slight elevation lift.
 * Must precede the focusable (e.g. `clickable`) in the chain, as it observes the focus of downstream nodes.
 */
@Composable
fun Modifier.focusRing(shape: Shape): Modifier = this then
	FocusRingElement(
		shape,
		if (LocalKeyboardMode.current.active) MaterialTheme.colorScheme.primary else Color.Unspecified,
		currentCompositeKeyHashCode
	)

private data class FocusRingElement(val shape: Shape, val color: Color, val key: CompositeKeyHashCode) :
	ModifierNodeElement<FocusRingNode>() {
	override fun create() = FocusRingNode(shape, color, key)

	override fun update(node: FocusRingNode) {
		node.shape = shape
		node.color = color
		node.key = key
		node.invalidatePlacement()
		node.invalidateLayer()
		node.invalidateDraw()
	}
}

private class FocusRingNode(var shape: Shape, var color: Color, var key: CompositeKeyHashCode) :
	Modifier.Node(),
	TraversableNode,
	FocusEventModifierNode,
	FocusRequesterModifierNode,
	LayoutModifierNode,
	DrawModifierNode {
	override val traverseKey get() = FocusRingNode::class
	private var focused = false
	private val ring get() = focused && color.isSpecified
	private val lift: GraphicsLayerScope.() -> Unit = {
		shadowElevation = 4.dp.toPx()
		shape = this@FocusRingNode.shape
	}

	override fun onFocusEvent(focusState: FocusState) {
		if (focused == focusState.isFocused) return
		focused = focusState.isFocused
		if (focused) (findNearestAncestor(FocusRootNode::class) as FocusRootNode?)?.memory?.save(this)
		invalidatePlacement()
		invalidateDraw()
	}

	override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
		val p = measurable.measure(constraints)
		// The layer exists only while the ring is shown, unfocused items stay layer-free.
		return layout(p.width, p.height) { if (ring) p.placeWithLayer(0, 0, layerBlock = lift) else p.place(0, 0) }
	}

	override fun ContentDrawScope.draw() {
		drawContent()
		if (!ring) return
		val w = 2.5.dp.toPx()
		translate(w / 2, w / 2) {
			drawOutline(
				shape.createOutline(Size(size.width - w, size.height - w), layoutDirection, this),
				color,
				style = Stroke(w)
			)
		}
	}
}
