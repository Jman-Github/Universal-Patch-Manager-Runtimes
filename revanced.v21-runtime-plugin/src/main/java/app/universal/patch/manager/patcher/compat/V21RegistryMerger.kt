@file:JvmName("V21RegistryMerger")

package app.universal.patch.manager.patcher.compat

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod

private const val REGISTRY = "Lcom/google/protobuf/ExtensionRegistryLite;"
private const val GETTER = "getEmptyRegistry"

// Called by the transformed v21 ClassMerger in both the Android plugin and the JVM host.
internal fun incomingMethods(incoming: Iterable<Method>, app: ClassDef): Iterable<Method> {
    if (app.type != REGISTRY) return incoming
    val getter = incoming.firstOrNull { it.name == GETTER && it.isRegistryGetter() } ?: return incoming
    val implementation = getter.implementation ?: return incoming
    val appMethods = app.methods
    if (appMethods.any { it.name == GETTER && it.parameterTypes.isEmpty() && it.returnType == REGISTRY }) return incoming
    val appInit = appMethods.firstOrNull { it.name == "<clinit>" } ?: return incoming
    val extensionInit = incoming.firstOrNull { it.name == "<clinit>" } ?: return incoming
    // Mutable caches on either side can be cleared or replaced after initialization.
    val finalFields = app.staticFields.filter { AccessFlags.FINAL.isSet(it.accessFlags) }.toSet()
    val lostWrites = extensionInit.constructedRegistryFields() - appInit.writtenRegistryFields()
    val lostSingletons = lostWrites.intersect(finalFields)
    if (lostSingletons.isEmpty()) return incoming
    val appSingletons = appInit.constructedRegistryFields().intersect(finalFields)
    val appGetter = appMethods.singleOrNull {
        // These protobuf APIs return a writable registry or a generated one.
        it.name != "newInstance" && it.name != "getGeneratedRegistry" &&
            it.isRegistryGetter() && it.suppliesRegistry(appSingletons)
    } ?: return incoming

    // Preserve the bundle's own null handling. Only guard direct returns of a
    // singleton whose initialization was lost.
    val instructions = implementation.instructions.toList()
    val returns = (1 until instructions.size).filter { index ->
        directlyReturnedField(instructions[index - 1], instructions[index]) in lostSingletons
    }
    if (returns.isEmpty()) return incoming
    val body = MutableMethodImplementation(implementation)
    for (index in returns.asReversed()) {
        val register = (instructions[index] as OneRegisterInstruction).registerA
        val originalReturn = body.newLabelForIndex(index)
        body.addInstruction(index, BuilderInstruction21t(Opcode.IF_NEZ, register, originalReturn))
        body.addInstruction(index + 1, BuilderInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, appGetter))
        body.addInstruction(index + 2, BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, register))
    }
    val repaired = ImmutableMethod(getter.definingClass, getter.name, getter.parameters, getter.returnType,
        getter.accessFlags, getter.annotations, getter.hiddenApiRestrictions, body)
    return incoming.map { if (it == getter) repaired else it }
}

private fun Method.suppliesRegistry(appSingletons: Set<FieldReference>): Boolean {
    val body = implementation ?: return false
    val instructions = body.instructions.toList()
    if (instructions.size < 2 || body.tryBlocks.isNotEmpty()) return false
    val producer = instructions[instructions.lastIndex - 1]
    val result = instructions.last()
    if (result.opcode != Opcode.RETURN_OBJECT) return false
    // YouTube 20.05.46 returns a fresh registry from its obfuscated factory.
    val register = (result as OneRegisterInstruction).registerA
    val factory = producer.constructorReceiver(noArguments = true) == register
    if (!factory && directlyReturnedField(producer, result) !in appSingletons) return false
    // Calling a method that writes app state or delegates can change unrelated behavior.
    return instructions.dropLast(2).all { instruction ->
        when (instruction.opcode) {
            Opcode.NOP, Opcode.SGET_OBJECT -> true
            Opcode.NEW_INSTANCE -> factory && ((instruction as ReferenceInstruction).reference as TypeReference).type == REGISTRY
            else -> instruction.opcode.setsRegister() && !instruction.opcode.canThrow()
        }
    }
}

private fun directlyReturnedField(read: Instruction, result: Instruction): FieldReference? {
    if (read.opcode != Opcode.SGET_OBJECT || result.opcode != Opcode.RETURN_OBJECT) return null
    if ((read as OneRegisterInstruction).registerA != (result as OneRegisterInstruction).registerA) return null
    return (read as ReferenceInstruction).reference as FieldReference
}

// A field explicitly set to null loses no value when the app's initializer wins.
// Track constructor results only in straight-line initializers, honoring later writes.
private fun Method.constructedRegistryFields(): Set<FieldReference> {
    val body = implementation ?: return emptySet()
    if (body.tryBlocks.isNotEmpty()) return emptySet()
    val fields = mutableSetOf<FieldReference>()
    var previous: Instruction? = null
    for (instruction in body.instructions) {
        if (instruction is OffsetInstruction) return emptySet()
        if (instruction.opcode == Opcode.SPUT_OBJECT) {
            val field = (instruction as ReferenceInstruction).reference as FieldReference
            if (field.definingClass == REGISTRY && field.type == REGISTRY) {
                val register = (instruction as OneRegisterInstruction).registerA
                if (previous?.constructorReceiver() == register) fields.add(field) else fields.remove(field)
            }
        }
        previous = instruction
        if (instruction.opcode == Opcode.RETURN_VOID) break
    }
    return fields
}

private fun Instruction.constructorReceiver(noArguments: Boolean = false): Int? {
    val receiver = when (opcode) {
        Opcode.INVOKE_DIRECT -> (this as FiveRegisterInstruction).registerC
        Opcode.INVOKE_DIRECT_RANGE -> (this as RegisterRangeInstruction).startRegister
        else -> return null
    }
    val method = (this as ReferenceInstruction).reference as MethodReference
    if (method.definingClass != REGISTRY || method.name != "<init>") return null
    // The boolean constructor creates protobuf's empty singleton. The copy
    // constructor can carry registered extensions from its argument.
    val parameters = method.parameterTypes
    return receiver.takeIf { parameters.isEmpty() || (!noArguments && parameters.singleOrNull()?.toString() == "Z") }
}

private fun Method.isRegistryGetter() = returnType == REGISTRY && parameterTypes.isEmpty() &&
    AccessFlags.PUBLIC.isSet(accessFlags) && AccessFlags.STATIC.isSet(accessFlags)

private fun Method.writtenRegistryFields(): Set<FieldReference> =
    implementation?.instructions?.mapNotNullTo(mutableSetOf()) {
        if (it.opcode != Opcode.SPUT_OBJECT) return@mapNotNullTo null
        val field = (it as ReferenceInstruction).reference as FieldReference
        field.takeIf { it.definingClass == REGISTRY && it.type == REGISTRY }
    }.orEmpty()
