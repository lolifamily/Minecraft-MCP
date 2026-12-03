package org.js.lolifamily.minecraftmcp.repl

import java.lang.invoke.CallSite
import java.lang.invoke.ConstantCallSite
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodHandles.Lookup
import java.lang.invoke.MethodType
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.ArrayDeque

/**
 * Bootstrap methods for `invokedynamic` call sites emitted by the access-widening bytecode transform in
 * `ScriptWeave`. Each bootstrap resolves a private/protected/package-private member via
 * [MethodHandles.privateLookupIn] and returns a [ConstantCallSite], which the JIT can inline.
 *
 * This class lives on the **game loader** (not `impl/`), so script classes loaded by the masking loader can resolve
 * it via parent delegation — same cross-loader pattern as [ReplBridge] and `PatchEnterCallback`.
 *
 * The call-site [MethodType] is not the real signature. Widening a member's access is only half the job: a call site
 * whose descriptor names an inaccessible class is rejected while the JVM resolves that descriptor, before any
 * bootstrap here runs (e.g. a descriptor naming package-private `kotlin.collections.EmptyMap` is rejected). So the
 * transform erases every inaccessible reference type in the call-site descriptor to [Any] and passes the real names
 * through as string bootstrap arguments instead.
 *
 * Two consequences for every bootstrap below:
 *  - `type` cannot be trusted for the member's real type — the field bootstraps read it reflectively via [findField],
 *    the method bootstraps take it from the `desc` argument.
 *  - Every returned handle is [MethodHandle.asType]'d to `type`, which inserts the casts between the erased [Any] view
 *    and the real types.
 *
 * `ScriptWeave` names each bootstrap by a descriptor it writes out itself, so all of them are `@JvmStatic` and spell
 * their return type: one inferred as [ConstantCallSite] would link against nothing, at the first private access.
 */
// Every public function here is a JVM bootstrap method, linked from generated invokedynamic bytecode rather than from
// source. Its fixed (Lookup, String invokedName, MethodType, ...) signature forces the unused invokedName parameter,
// and that signature and the number of bootstraps are ABI rather than complexity — hence the object-wide suppression.
@Suppress("unused", "UnusedParameter", "LongParameterList", "TooManyFunctions", "kotlin:S1172")
object AccessBridge {

    private val LOOKUP = MethodHandles.lookup()

    private fun resolve(owner: String, caller: Lookup): Class<*> =
        Class.forName(owner.replace('/', '.'), false, caller.lookupClass().classLoader)

    /**
     * [MethodHandles.privateLookupIn] on [cls], or [caller] where its module refuses to open — java.base being the
     * one that does.
     *
     * [findMethodOwner] and [findField] resolve onto the DECLARING class, which for an inherited member is not the
     * call-site owner `ScriptWeave`'s opaque-package filter saw: a snippet subclassing a JDK type reaches its own
     * `protected` members through here. Falling back to [caller], the call site's own access, is what keeps the bridge
     * from granting LESS than the bytecode it replaced; [LOOKUP] is related to neither class and refuses.
     */
    private fun lookupIn(cls: Class<*>, caller: Lookup): Lookup = try {
        MethodHandles.privateLookupIn(cls, LOOKUP)
    } catch (_: IllegalAccessException) {
        caller
    }

    /** [ref] and its superclasses, nearest first. */
    private fun superclasses(ref: Class<*>): Sequence<Class<*>> = generateSequence(ref) { it.superclass }

    /**
     * The field [ref] resolves [field] to. The transform emits the reference-site owner, but a private field can be
     * declared on a superclass, where `privateLookupIn(subclass)` cannot reach it. Interfaces are searched last,
     * transitively, for constants.
     *
     * [wantStatic] is the CALL SITE's kind — GETFIELD wants an instance field, GETSTATIC a static one — and a mismatch
     * keeps walking. Load-bearing on an obf runtime, where proguard reuses one name across a hierarchy: `BlockPos.CODEC`
     * and the `Vec3i.x` it inherits are both `a`.
     */
    private fun findField(ref: Class<*>, field: String, wantStatic: Boolean): Field =
        superclasses(ref).firstNotNullOfOrNull { declaredField(it, field, wantStatic) }
            ?: interfaceClosure(ref).firstNotNullOfOrNull { declaredField(it, field, wantStatic) }
            ?: throw NoSuchFieldException("$ref.$field")

    /** [c]'s own [field] of the wanted kind, or null. */
    private fun declaredField(c: Class<*>, field: String, wantStatic: Boolean): Field? = try {
        c.getDeclaredField(field).takeIf { Modifier.isStatic(it.modifiers) == wantStatic }
    } catch (_: NoSuchFieldException) {
        null
    }

    /**
     * The class in [ref]'s hierarchy that declares [method] with [mt]'s parameter types — the method analogue of
     * [findField]. Falls back to [ref] when nothing matches.
     */
    private fun findMethodOwner(ref: Class<*>, method: String, mt: MethodType): Class<*> {
        val params = mt.parameterArray()
        return superclasses(ref).firstOrNull { declares(it, method, params) }
            ?: interfaceClosure(ref).firstOrNull { declares(it, method, params) }
            ?: ref
    }

    /** The spread is a copy per candidate class, once per call site: the JVM links each one only once. */
    @Suppress("SpreadOperator")
    private fun declares(c: Class<*>, method: String, params: Array<out Class<*>>): Boolean = try {
        c.getDeclaredMethod(method, *params)
        true
    } catch (_: NoSuchMethodException) {
        false
    }

    /** Every interface reachable from [ref], breadth-first. */
    private fun interfaceClosure(ref: Class<*>): Set<Class<*>> {
        val queue = ArrayDeque<Class<*>>()
        for (c in superclasses(ref)) queue.addAll(c.interfaces)
        val seen = LinkedHashSet<Class<*>>()
        while (true) {
            val i = queue.poll() ?: return seen
            if (seen.add(i)) queue.addAll(i.interfaces)
        }
    }

    // ---- field bootstraps -------------------------------------------------------------------

    /** Bootstrap a `GETFIELD` call site. */
    @JvmStatic
    fun fieldGet(caller: Lookup, invokedName: String, type: MethodType, owner: String, field: String): CallSite {
        val f = findField(resolve(owner, caller), field, false)
        val cls = f.declaringClass
        return ConstantCallSite(lookupIn(cls, caller).findGetter(cls, field, f.type).asType(type))
    }

    /** Bootstrap a `PUTFIELD` call site. */
    @JvmStatic
    fun fieldSet(caller: Lookup, invokedName: String, type: MethodType, owner: String, field: String): CallSite {
        val f = findField(resolve(owner, caller), field, false)
        val cls = f.declaringClass
        return ConstantCallSite(lookupIn(cls, caller).findSetter(cls, field, f.type).asType(type))
    }

    /** Bootstrap a `GETSTATIC` call site. */
    @JvmStatic
    fun staticFieldGet(caller: Lookup, invokedName: String, type: MethodType, owner: String, field: String): CallSite {
        val f = findField(resolve(owner, caller), field, true)
        val cls = f.declaringClass
        return ConstantCallSite(lookupIn(cls, caller).findStaticGetter(cls, field, f.type).asType(type))
    }

    /** Bootstrap a `PUTSTATIC` call site. */
    @JvmStatic
    fun staticFieldSet(caller: Lookup, invokedName: String, type: MethodType, owner: String, field: String): CallSite {
        val f = findField(resolve(owner, caller), field, true)
        val cls = f.declaringClass
        return ConstantCallSite(lookupIn(cls, caller).findStaticSetter(cls, field, f.type).asType(type))
    }

    // ---- method bootstraps ------------------------------------------------------------------

    /** Bootstrap an `INVOKEVIRTUAL`/`INVOKEINTERFACE` call site; the real signature is in `desc`, the declaring class
     *  resolved via [findMethodOwner]. */
    @JvmStatic
    fun virtualCall(caller: Lookup, invokedName: String, type: MethodType, owner: String, method: String, desc: String): CallSite {
        val mt = MethodType.fromMethodDescriptorString(desc, caller.lookupClass().classLoader)
        val cls = findMethodOwner(resolve(owner, caller), method, mt)
        val mh = try {
            lookupIn(cls, caller).findVirtual(cls, method, mt)
        } catch (e: NoSuchMethodException) {
            backingField(cls, method, mt, true, caller, e)
        }
        return ConstantCallSite(mh.asType(type))
    }

    /**
     * A Kotlin `private val` has a backing field and no accessor, yet the metadata flip makes the frontend emit
     * `getXxx()` against it — resolve such a call to the field instead. An `object`, companion or top-level property
     * backs onto a STATIC field, so [hasReceiver] says whether the call site passes one that the handle has to swallow.
     *
     * Matched field-to-accessor, never the reverse: the mapping is not injective, `setEmpty` being the setter of both
     * `empty` and `isEmpty`.
     */
    private fun backingField(
        cls: Class<*>,
        method: String,
        mt: MethodType,
        hasReceiver: Boolean,
        caller: Lookup,
        cause: NoSuchMethodException,
    ): MethodHandle {
        val get = mt.parameterCount() == 0 && mt.returnType() != Void.TYPE
        val set = mt.parameterCount() == 1 && mt.returnType() == Void.TYPE
        val accessor = if (get || set) findAccessor(cls, method, get, hasReceiver, caller) else null
        return accessor ?: throw cause   // not a property accessor either — report the call that was actually made
    }

    /** The handle standing in for accessor [method], or null when no field in [cls]'s reach backs it. */
    private fun findAccessor(cls: Class<*>, method: String, get: Boolean, hasReceiver: Boolean, caller: Lookup): MethodHandle? {
        val f = superclasses(cls).flatMap { it.declaredFields.asSequence() }
            .firstOrNull { method == if (get) getterName(it.name) else setterName(it.name) }
        if (f != null) return fieldHandle(f, get, hasReceiver, caller)
        // A companion's backing field is outside its own hierarchy: a static on the class it is the companion of.
        val host = cls.declaringClass ?: return null
        if (!hasReceiver || !isCompanion(cls, host)) return null
        return findAccessor(host, method, get, false, caller)?.let { MethodHandles.dropArguments(it, 0, cls) }
    }

    /** [f] as the accessor it backs, or null where it needs an instance a static call site does not have. */
    private fun fieldHandle(f: Field, get: Boolean, hasReceiver: Boolean, caller: Lookup): MethodHandle? {
        val c = f.declaringClass
        val lk = lookupIn(c, caller)
        if (!Modifier.isStatic(f.modifiers)) {
            if (!hasReceiver) return null
            return if (get) lk.findGetter(c, f.name, f.type) else lk.findSetter(c, f.name, f.type)
        }
        val mh = if (get) lk.findStaticGetter(c, f.name, f.type) else lk.findStaticSetter(c, f.name, f.type)
        return if (hasReceiver) MethodHandles.dropArguments(mh, 0, c) else mh
    }

    /** Whether [cls] is [host]'s companion object, which the host holds in a static field. */
    private fun isCompanion(cls: Class<*>, host: Class<*>): Boolean =
        host.declaredFields.any { Modifier.isStatic(it.modifiers) && it.type == cls }

    /** `JvmAbi.getterName`: an `is`-prefixed property is already its own getter. */
    private fun getterName(prop: String): String = if (isPrefixed(prop)) prop else "get" + capitalize(prop)

    /** `JvmAbi.setterName`: the `is` is dropped rather than kept — `isEmpty` sets via `setEmpty`. */
    private fun setterName(prop: String): String = "set" + if (isPrefixed(prop)) prop.substring(2) else capitalize(prop)

    /** `JvmAbi.startsWithIsPrefix`: `is` followed by anything that is not a lower-case letter. */
    private fun isPrefixed(name: String): Boolean = name.startsWith("is") && name.length != 2 && name[2] !in 'a'..'z'

    /** Kotlin capitalizes ASCII only, so `URL` and `_options` keep their head. */
    private fun capitalize(s: String): String = if (s.isNotEmpty() && s[0] in 'a'..'z') s[0].uppercaseChar() + s.substring(1) else s

    /** Bootstrap an `INVOKESTATIC` call site; the real signature is in `desc`, the declaring class resolved via
     *  [findMethodOwner]. */
    @JvmStatic
    fun staticCall(caller: Lookup, invokedName: String, type: MethodType, owner: String, method: String, desc: String): CallSite {
        val mt = MethodType.fromMethodDescriptorString(desc, caller.lookupClass().classLoader)
        val cls = findMethodOwner(resolve(owner, caller), method, mt)
        val mh = try {
            lookupIn(cls, caller).findStatic(cls, method, mt)
        } catch (e: NoSuchMethodException) {
            backingField(cls, method, mt, false, caller, e)   // a top-level `private val` is a static field
        }
        return ConstantCallSite(mh.asType(type))
    }

    // ---- type bootstraps --------------------------------------------------------------------
    // For a type instruction on a class the snippet cannot name: the class is resolved here, by name, where loading
    // is not access-checked. `owner` is an internal name, or an array descriptor.

    /** Bootstrap `checkcast`. The identity handle takes exactly that class, so `asType` from the call site's Object
     *  inserts checkcast's own check: null passes, anything else that is not an instance throws ClassCastException. */
    @JvmStatic
    fun checkCast(caller: Lookup, invokedName: String, type: MethodType, owner: String): CallSite =
        ConstantCallSite(MethodHandles.identity(resolve(owner, caller)).asType(type))

    /** Bootstrap `instanceof`: [Class.isInstance] is the same test, null failing it. */
    @JvmStatic
    fun instanceOf(caller: Lookup, invokedName: String, type: MethodType, owner: String): CallSite {
        val test = MethodType.methodType(Boolean::class.javaPrimitiveType, Any::class.java)
        val isInstance = LOOKUP.findVirtual(Class::class.java, "isInstance", test)
        return ConstantCallSite(isInstance.bindTo(resolve(owner, caller)).asType(type))
    }

    /** Bootstrap `anewarray`: `owner` is the element class, and the array a real array of it, so storing anything else
     *  still throws ArrayStoreException. */
    @JvmStatic
    fun newArray(caller: Lookup, invokedName: String, type: MethodType, owner: String): CallSite =
        ConstantCallSite(MethodHandles.arrayConstructor(resolve(owner, caller).arrayType()).asType(type))

    /** Bootstrap a class literal, `::class`, as a dynamic constant. */
    @JvmStatic
    fun classConstant(caller: Lookup, name: String, type: Class<*>, owner: String): Class<*> = resolve(owner, caller)

    // ---- invokespecial bootstraps -----------------------------------------------------------
    // Reached only for the calls ScriptWeave's bridgeSpecial reroutes; every other invokespecial runs as written.

    /** Bootstrap a constructor call; `desc` is the constructor's own, and the instance comes back as the call's result.
     *  Resolved like every other member the bridge reaches, so a non-public constructor opens too. */
    @JvmStatic
    fun construct(caller: Lookup, invokedName: String, type: MethodType, owner: String, desc: String): CallSite {
        val cls = resolve(owner, caller)
        val mt = MethodType.fromMethodDescriptorString(desc, caller.lookupClass().classLoader)
        return ConstantCallSite(lookupIn(cls, caller).findConstructor(cls, mt).asType(type))
    }

    /** Bootstrap a `super.method(...)` call, opened like every other member: invokespecial from the declaring class
     *  [findMethodOwner] finds selects what the snippet's call would have — the first declaration up from the class
     *  the call names. */
    @JvmStatic
    fun superCall(caller: Lookup, invokedName: String, type: MethodType, owner: String, method: String, desc: String): CallSite {
        val mt = MethodType.fromMethodDescriptorString(desc, caller.lookupClass().classLoader)
        val cls = findMethodOwner(resolve(owner, caller), method, mt)
        val lk = lookupIn(cls, caller)
        val mh = if (lk === caller) {
            caller.findSpecial(cls, method, mt, caller.lookupClass())
        } else {
            lk.findSpecial(cls, method, mt, cls)
        }
        return ConstantCallSite(mh.asType(type))
    }
}
