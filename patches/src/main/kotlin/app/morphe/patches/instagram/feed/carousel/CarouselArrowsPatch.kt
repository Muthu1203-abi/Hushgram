/*
 * Copyright 2026 HushGram contributors
 * https://github.com/SysAdminDoc/HushGram
 */
package app.morphe.patches.instagram.feed.carousel

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patches.instagram.misc.extension.EXTENSION_PACKAGE
import app.morphe.patches.instagram.misc.extension.enableStatus
import app.morphe.patches.instagram.misc.extension.instagramExtensionPatch
import app.morphe.patches.instagram.misc.extension.requireStatusMethod
import app.morphe.patches.instagram.misc.settings.settingsPatch
import app.morphe.patches.shared.compat.AppCompatibilities
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val PATCH = "Carousel arrows"

/** Instagram's carousel pager. Its name survives minifying, as Peek at the next carousel page relies on too. */
internal const val REBOUND_VIEW_PAGER = "Lcom/instagram/common/ui/widget/reboundviewpager/ReboundViewPager;"
internal const val CAROUSEL_TARGETS = "$EXTENSION_PACKAGE/feed/CarouselTargets;"
internal const val CAROUSEL_TURN = "$CAROUSEL_TARGETS->turn(Ljava/lang/Object;IF)V"
internal const val CAROUSEL_ENDLESS = "$EXTENSION_PACKAGE/feed/CarouselEndless;"
internal const val MOTION_EVENT = "Landroid/view/MotionEvent;"
internal const val ENDLESS_INTERCEPTED = "$CAROUSEL_ENDLESS->intercepted(Landroid/view/View;$MOTION_EVENT)V"
internal const val ENDLESS_TOUCHED = "$CAROUSEL_ENDLESS->touched(Landroid/view/View;$MOTION_EVENT)V"

/** The pager's two touch methods, each with the call Endless carousel puts first in it. */
internal val CAROUSEL_TOUCHES = listOf("onInterceptTouchEvent" to ENDLESS_INTERCEPTED, "onTouchEvent" to ENDLESS_TOUCHED)

/** The page change's code: the page to a float, the speed to a double, "animate", the pager's own spring call, done. */
private val TURN_SHAPE = listOf(Opcode.INT_TO_FLOAT, Opcode.FLOAT_TO_DOUBLE, Opcode.CONST_4, Opcode.INVOKE_STATIC, Opcode.RETURN_VOID)

private fun refuse(detail: String): Nothing = throw PatchException("$PATCH: $detail")


/**
 * Endless carousel (#1009): the pager's own onInterceptTouchEvent and onTouchEvent, each an instance
 * (MotionEvent)Z with code, are where the extension sees a swipe past a carousel's last or first
 * page. Refused when either is missing or already tells [CAROUSEL_ENDLESS].
 */
internal fun BytecodePatchContext.findCarouselTouches() {
    val pager = classDefByOrNull(REBOUND_VIEW_PAGER) ?: refuse("no $REBOUND_VIEW_PAGER, Instagram's carousel pager")
    CAROUSEL_TOUCHES.forEach { (name, _) ->
        val method = pager.methods.singleOrNull { it.isTouch(name) && it.implementation != null }
            ?: refuse("$REBOUND_VIEW_PAGER has no $name($MOTION_EVENT)Z of its own")
        val code = method.implementation!!.instructions
        if (code.any { ((it as? ReferenceInstruction)?.reference as? MethodReference)?.definingClass == CAROUSEL_ENDLESS }) {
            refuse("$REBOUND_VIEW_PAGER->$name already calls $CAROUSEL_ENDLESS")
        }
    }
}

/**
 * Hands each touch to [CAROUSEL_ENDLESS] first thing in the pager's two touch methods, with the pager,
 * before Instagram reads either. The extension only reads the event, and nothing else of the pager's
 * changes: what each method does and answers stays Instagram's.
 */
internal fun BytecodePatchContext.applyCarouselTouches() {
    val pager = mutableClassDefBy(REBOUND_VIEW_PAGER)
    CAROUSEL_TOUCHES.forEach { (name, hook) ->
        pager.methods.single { it.isTouch(name) }.addInstructions(0, "invoke-static/range { p0 .. p1 }, $hook")
    }
}

private fun Method.isTouch(name: String) =
    this.name == name && returnType == "Z" && parameterTypes.map(Any::toString) == listOf(MOTION_EVENT) &&
        !AccessFlags.STATIC.isSet(accessFlags)

/**
 * The pager's one instance method taking a page and a speed whose code is [TURN_SHAPE], handing the
 * pager, the speed, the page and true (animate) to the pager's own static spring call. The jump without
 * an animation takes the page alone and hands false, so it never matches. The pager and the method
 * have to be public, since the bridge calls it from the extension's package.
 */
internal fun BytecodePatchContext.findCarouselTurn(): Method {
    val pager = classDefByOrNull(REBOUND_VIEW_PAGER) ?: refuse("no $REBOUND_VIEW_PAGER, Instagram's carousel pager")
    if (!AccessFlags.PUBLIC.isSet(pager.accessFlags)) refuse("$REBOUND_VIEW_PAGER isn't public, so the extension can't call it")
    val turns = pager.methods.filter { method ->
        if (AccessFlags.STATIC.isSet(method.accessFlags) || method.returnType != "V") return@filter false
        if (method.parameterTypes.map(Any::toString) != listOf("I", "F")) return@filter false
        val code = method.implementation?.instructions?.toList() ?: return@filter false
        if (code.map { it.opcode } != TURN_SHAPE) return@filter false
        if ((code[2] as NarrowLiteralInstruction).narrowLiteral != 1) return@filter false
        val spring = (code[3] as ReferenceInstruction).reference as MethodReference
        spring.definingClass == REBOUND_VIEW_PAGER && spring.returnType == "V" &&
            spring.parameterTypes.map(Any::toString) == listOf(REBOUND_VIEW_PAGER, "D", "F", "Z")
    }
    val turn = turns.singleOrNull()
        ?: refuse("expected one method of $REBOUND_VIEW_PAGER sliding to a page at a speed, found ${turns.size}")
    if (!AccessFlags.PUBLIC.isSet(turn.accessFlags)) refuse("$REBOUND_VIEW_PAGER->${turn.name}, the page change, isn't public, so the extension can't call it")
    return turn
}

/** Writes the bridge's body: the pager handed over, cast back, slides to the page at the speed. */
internal fun BytecodePatchContext.applyCarouselArrows(turn: Method) {
    val stub = mutableClassDefBy(CAROUSEL_TARGETS).methods.singleOrNull {
        it.name == "turn" && AccessFlags.STATIC.isSet(it.accessFlags) && it.returnType == "V" &&
            it.parameterTypes.map(Any::toString) == listOf("Ljava/lang/Object;", "I", "F")
    } ?: refuse("$CAROUSEL_TARGETS has no static void turn(Object, int, float)")
    stub.addInstructions(
        0,
        """
            check-cast p0, $REBOUND_VIEW_PAGER
            invoke-virtual { p0, p1, p2 }, $REBOUND_VIEW_PAGER->${turn.name}(IF)V
            return-void
        """,
    )
}
