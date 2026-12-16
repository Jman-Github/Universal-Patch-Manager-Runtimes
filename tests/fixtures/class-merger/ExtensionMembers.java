import DEX_PACKAGE.AccessFlags;
import DEX_PACKAGE.Opcode;
import DEX_PACKAGE.iface.ClassDef;
import DEX_PACKAGE.iface.Field;
import DEX_PACKAGE.iface.Method;
import DEX_PACKAGE.iface.MethodImplementation;
import DEX_PACKAGE.iface.instruction.Instruction;
import DEX_PACKAGE.iface.instruction.OffsetInstruction;
import DEX_PACKAGE.iface.instruction.OneRegisterInstruction;
import DEX_PACKAGE.iface.instruction.ReferenceInstruction;
import DEX_PACKAGE.immutable.ImmutableClassDef;
import DEX_PACKAGE.immutable.ImmutableField;
import DEX_PACKAGE.immutable.ImmutableMethod;
import DEX_PACKAGE.immutable.ImmutableMethodImplementation;
import DEX_PACKAGE.immutable.ImmutableMethodParameter;
import DEX_PACKAGE.immutable.instruction.ImmutableInstruction10x;
import DEX_PACKAGE.immutable.instruction.ImmutableInstruction11n;
import DEX_PACKAGE.immutable.instruction.ImmutableInstruction11x;
import DEX_PACKAGE.immutable.instruction.ImmutableInstruction21c;
import DEX_PACKAGE.immutable.instruction.ImmutableInstruction21t;
import DEX_PACKAGE.immutable.instruction.ImmutableInstruction35c;
import DEX_PACKAGE.immutable.reference.ImmutableFieldReference;
import DEX_PACKAGE.immutable.reference.ImmutableMethodReference;
import DEX_PACKAGE.immutable.reference.ImmutableTypeReference;
import DEX_PACKAGE.immutable.value.ImmutableIntEncodedValue;
import java.util.*;

public class ExtensionMembers {
    private static final int FLAGS = AccessFlags.PUBLIC.getValue() | AccessFlags.STATIC.getValue();
    private static Field field(String type, String name, int value) {
        return new ImmutableField(type, name, "I", FLAGS,
            new ImmutableIntEncodedValue(value), Set.of(), Set.of());
    }
    private static Method method(String type, String name, String result, String... parameters) {
        var args = Arrays.stream(parameters)
            .map(p -> new ImmutableMethodParameter(p, Set.of(), null)).toList();
        return new ImmutableMethod(type, name, args, result,
            FLAGS | AccessFlags.NATIVE.getValue(), Set.of(), Set.of(), null);
    }
    private static ClassDef type(String descriptor, List<Field> fields, List<Method> methods) {
        return new ImmutableClassDef(descriptor, AccessFlags.PUBLIC.getValue(), "Ljava/lang/Object;",
            List.of(), null, Set.of(), fields, methods);
    }
    private static ClassDef merge(String operation, ClassDef existing, ClassDef incoming) throws Exception {
        var merger = Class.forName("PATCHER_PACKAGE.util.ClassMerger");
        var function = merger.getDeclaredMethod(operation, ClassDef.class, ClassDef.class);
        function.setAccessible(true);
        return (ClassDef) function.invoke(merger.getField("INSTANCE").get(null), existing, incoming);
    }
    private static List<Field> fields(ClassDef type) {
        var result = new ArrayList<Field>();
        type.getFields().forEach(result::add);
        return result;
    }
    private static List<Method> methods(ClassDef type) {
        var result = new ArrayList<Method>();
        type.getMethods().forEach(result::add);
        return result;
    }
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void verifyFields() throws Exception {
        var descriptor = "Lapp/morphe/extension/facebook/theme/AmoledTheme;";
        var existing = type(descriptor, List.of(field(descriptor, "existing", 7)), List.of());
        var incoming = type(descriptor, List.of(
            field(descriptor, "existing", 9), field(descriptor, "PAGE", 42)), List.of());
        var merged = merge("addMissingFields", existing, incoming);
        var members = fields(merged);
        check(members.stream().anyMatch(f -> f.getName().equals("PAGE") &&
            f.getType().equals("I") && AccessFlags.STATIC.isSet(f.getAccessFlags())),
            "Missing incoming static PAGE:I");
        check(members.size() == 2, "Duplicated existing fields");
        var kept = members.stream().filter(f -> f.getName().equals("existing")).findFirst().orElseThrow();
        check(((DEX_PACKAGE.iface.value.IntEncodedValue) kept.getInitialValue()).getValue() == 7,
            "Overwrote an existing field value");
        check(fields(merge("addMissingFields", merged, incoming)).size() == 2, "Field merge is not idempotent");
        check(fields(merge("addMissingFields", existing, type(descriptor, List.of(), List.of()))).size() == 1,
            "An empty extension duplicated existing fields");
    }
    private static void verifyMethods() throws Exception {
        var descriptor = "Lapp/morphe/extension/youtube/patches/HideStatusBarPatch;";
        var existing = type(descriptor, List.of(), List.of(method(descriptor, "existing", "V")));
        var incoming = type(descriptor, List.of(), List.of(
            method(descriptor, "existing", "V"),
            method(descriptor, "isPatchIncluded", "Z"),
            method(descriptor, "isPatchIncluded", "Z", "I"),
            method(descriptor, "isPatchIncluded", "I")));
        var merged = merge("addMissingMethods", existing, incoming);
        var members = methods(merged);
        check(members.stream().anyMatch(m -> m.getName().equals("isPatchIncluded") &&
            m.getParameterTypes().isEmpty() && m.getReturnType().equals("Z") &&
            AccessFlags.STATIC.isSet(m.getAccessFlags())), "Missing incoming isPatchIncluded()Z");
        check(members.size() == 4, "Lost an overload or duplicated an existing method");
        check(methods(merge("addMissingMethods", merged, incoming)).size() == 4, "Method merge is not idempotent");
        check(methods(merge("addMissingMethods", existing, type(descriptor, List.of(), List.of()))).size() == 1,
            "An empty extension duplicated existing methods");
    }
    private static List<Object> instructions(MethodImplementation body) {
        var result = new ArrayList<Object>();
        for (var instruction : body.getInstructions()) {
            result.add(instruction.getOpcode());
            if (instruction instanceof OneRegisterInstruction i) result.add(i.getRegisterA());
            if (instruction instanceof ReferenceInstruction i) result.add(i.getReference());
            if (instruction instanceof OffsetInstruction i) result.add(i.getCodeOffset());
        }
        return result;
    }
    private static Method registryConstructor(String registry, String... parameterTypes) {
        var parameters = Arrays.stream(parameterTypes)
            .map(p -> new ImmutableMethodParameter(p, Set.of(), null)).toList();
        return new ImmutableMethod(registry, "<init>", parameters, "V", AccessFlags.CONSTRUCTOR.getValue(),
            Set.of(), Set.of(), new ImmutableMethodImplementation(1 + parameters.size(), List.of(
                new ImmutableInstruction35c(Opcode.INVOKE_DIRECT, 1, 0, 0, 0, 0, 0,
                    new ImmutableMethodReference("Ljava/lang/Object;", "<init>", List.of(), "V")),
                new ImmutableInstruction10x(Opcode.RETURN_VOID)), List.of(), List.of()));
    }
    private static Method classInitializer(Field singleton, String parameterType) {
        String descriptor = singleton.getDefiningClass();
        var code = new ArrayList<Instruction>();
        code.add(new ImmutableInstruction21c(Opcode.NEW_INSTANCE, 0, new ImmutableTypeReference(descriptor)));
        var parameters = parameterType == null ? List.<String>of() : List.of(parameterType);
        if ("Z".equals(parameterType)) {
            code.add(new ImmutableInstruction11n(Opcode.CONST_4, 1, 1));
        } else if (descriptor.equals(parameterType)) {
            code.add(new ImmutableInstruction21c(Opcode.SGET_OBJECT, 1,
                new ImmutableFieldReference("LOther;", "registeredExtensions", descriptor)));
        }
        code.add(new ImmutableInstruction35c(Opcode.INVOKE_DIRECT, 1 + parameters.size(), 0, 1, 0, 0, 0,
            new ImmutableMethodReference(descriptor, "<init>", parameters, "V")));
        code.add(new ImmutableInstruction21c(Opcode.SPUT_OBJECT, 0, singleton));
        code.add(new ImmutableInstruction10x(Opcode.RETURN_VOID));
        var body = new ImmutableMethodImplementation(2, code, List.of(), List.of());
        return new ImmutableMethod(descriptor, "<clinit>", List.of(), "V",
            AccessFlags.STATIC.getValue() | AccessFlags.CONSTRUCTOR.getValue(), Set.of(), Set.of(), body);
    }
    private static Method fieldGetter(String name, Field field, Opcode read, Opcode result) {
        var body = new ImmutableMethodImplementation(1, List.of(
            new ImmutableInstruction21c(read, 0, field),
            new ImmutableInstruction11x(result, 0)), List.of(), List.of());
        return new ImmutableMethod(field.getDefiningClass(), name, List.of(), field.getType(),
            FLAGS, Set.of(), Set.of(), body);
    }
    private static Method clearField(String name, Field field) {
        var body = new ImmutableMethodImplementation(1, List.of(
            new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
            new ImmutableInstruction21c(Opcode.SPUT_OBJECT, 0, field),
            new ImmutableInstruction10x(Opcode.RETURN_VOID)), List.of(), List.of());
        int flags = name.equals("<clinit>") ? AccessFlags.STATIC.getValue() | AccessFlags.CONSTRUCTOR.getValue() : FLAGS;
        return new ImmutableMethod(field.getDefiningClass(), name, List.of(), "V", flags, Set.of(), Set.of(), body);
    }
    private static Method registryFactory(String registry, String name) {
        // The stock YouTube 20.05.46 getter constructs a registry after touching another class.
        var body = new ImmutableMethodImplementation(1, List.of(
            new ImmutableInstruction21c(Opcode.SGET_OBJECT, 0,
                new ImmutableFieldReference("LOther;", "a", "LOther;")),
            new ImmutableInstruction21c(Opcode.NEW_INSTANCE, 0, new ImmutableTypeReference(registry)),
            new ImmutableInstruction35c(Opcode.INVOKE_DIRECT, 1, 0, 0, 0, 0, 0,
                new ImmutableMethodReference(registry, "<init>", List.of(), "V")),
            new ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)), List.of(), List.of());
        return new ImmutableMethod(registry, name, List.of(), registry, FLAGS, Set.of(), Set.of(), body);
    }
    private enum RegistryCase {
        DIRECT, FACTORY, HANDLES_NULL, AMBIGUOUS, INCIDENTAL_READ, CLEARS_FIELD, NULL_INITIALIZER,
        RESETTABLE, FACTORY_WITH_NULL_CACHE, FACTORY_WITH_MUTABLE_CACHE, MUTABLE_APP_CACHE, GETTER_WITH_NEW_INSTANCE,
        COPIED_APP_REGISTRY, COPIED_EXTENSION_REGISTRY
    }

    private static void verifyRegistryAlias(String appGetter, boolean existingInit, boolean incomingInit, boolean sharedField) throws Exception {
        verifyRegistryAlias(appGetter, existingInit, incomingInit, sharedField, RegistryCase.DIRECT);
    }
    private static void verifyRegistryAlias(String appGetter, boolean existingInit, boolean incomingInit,
            boolean sharedField, RegistryCase scenario) throws Exception {
        var registry = "Lcom/google/protobuf/ExtensionRegistryLite;";
        boolean resettableAppCache = scenario == RegistryCase.MUTABLE_APP_CACHE ||
            scenario == RegistryCase.FACTORY_WITH_MUTABLE_CACHE;
        boolean mutableAppField = resettableAppCache || scenario == RegistryCase.CLEARS_FIELD ||
            scenario == RegistryCase.FACTORY_WITH_NULL_CACHE;
        int appFlags = mutableAppField ? FLAGS : FLAGS | AccessFlags.FINAL.getValue();
        var originalField = new ImmutableField(registry, "a", registry, appFlags, null, Set.of(), Set.of());
        int extensionFlags = scenario == RegistryCase.RESETTABLE ? FLAGS : FLAGS | AccessFlags.FINAL.getValue();
        var extensionField = sharedField ? originalField
            : new ImmutableField(registry, "EMPTY_REGISTRY_LITE", registry, extensionFlags, null, Set.of(), Set.of());
        var original = fieldGetter(appGetter, originalField, Opcode.SGET_OBJECT, Opcode.RETURN_OBJECT);
        var getter = fieldGetter("getEmptyRegistry", extensionField, Opcode.SGET_OBJECT, Opcode.RETURN_OBJECT);
        boolean factory = scenario == RegistryCase.FACTORY || scenario == RegistryCase.FACTORY_WITH_NULL_CACHE ||
            scenario == RegistryCase.FACTORY_WITH_MUTABLE_CACHE;
        if (factory) {
            original = registryFactory(registry, appGetter);
        }
        if (scenario == RegistryCase.INCIDENTAL_READ) {
            // Merely reading a registry does not make this method its getter.
            var body = new ImmutableMethodImplementation(2, List.of(
                new ImmutableInstruction21c(Opcode.SGET_OBJECT, 0, originalField),
                new ImmutableInstruction11n(Opcode.CONST_4, 1, 0),
                new ImmutableInstruction11x(Opcode.RETURN_OBJECT, 1)), List.of(), List.of());
            original = new ImmutableMethod(registry, appGetter, List.of(), registry, FLAGS, Set.of(), Set.of(), body);
        }
        if (scenario == RegistryCase.CLEARS_FIELD) {
            var body = new ImmutableMethodImplementation(1, List.of(
                new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                new ImmutableInstruction21c(Opcode.SPUT_OBJECT, 0, originalField),
                new ImmutableInstruction21c(Opcode.SGET_OBJECT, 0, originalField),
                new ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)), List.of(), List.of());
            original = new ImmutableMethod(registry, appGetter, List.of(), registry, FLAGS, Set.of(), Set.of(), body);
        }
        if (scenario == RegistryCase.HANDLES_NULL) {
            // Return the app's field when the extension field is null.
            var body = new ImmutableMethodImplementation(1, List.of(
                new ImmutableInstruction21c(Opcode.SGET_OBJECT, 0, extensionField),
                new ImmutableInstruction21t(Opcode.IF_NEZ, 0, 4),
                new ImmutableInstruction21c(Opcode.SGET_OBJECT, 0, originalField),
                new ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)), List.of(), List.of());
            getter = new ImmutableMethod(registry, "getEmptyRegistry", List.of(), registry, FLAGS, Set.of(), Set.of(), body);
        }
        var overload = method(registry, "getEmptyRegistry", registry, "I");
        var extraField = field(registry, "extraField", 7);
        var extraMethod = fieldGetter("extraMethod", extraField, Opcode.SGET, Opcode.RETURN);
        var appMethods = new ArrayList<>(List.of(original, registryConstructor(registry)));
        if (scenario == RegistryCase.COPIED_APP_REGISTRY) appMethods.add(registryConstructor(registry, registry));
        if (scenario == RegistryCase.FACTORY_WITH_NULL_CACHE) {
            appMethods.add(clearField("<clinit>", originalField));
        } else if (existingInit) {
            appMethods.add(classInitializer(originalField, scenario == RegistryCase.COPIED_APP_REGISTRY ? registry : null));
        }
        if (scenario == RegistryCase.FACTORY_WITH_NULL_CACHE || scenario == RegistryCase.FACTORY_WITH_MUTABLE_CACHE) {
            appMethods.add(fieldGetter("cached", originalField, Opcode.SGET_OBJECT, Opcode.RETURN_OBJECT));
        }
        if (resettableAppCache) appMethods.add(clearField("resetCache", originalField));
        if (scenario == RegistryCase.AMBIGUOUS) appMethods.add(fieldGetter("b", originalField, Opcode.SGET_OBJECT, Opcode.RETURN_OBJECT));
        if (scenario == RegistryCase.GETTER_WITH_NEW_INSTANCE) appMethods.add(registryFactory(registry, "newInstance"));
        var existing = type(registry, List.of(originalField), appMethods);
        var extensionConstructor = registryConstructor(registry, scenario == RegistryCase.COPIED_EXTENSION_REGISTRY ? registry : "Z");
        var incomingMethods = new ArrayList<>(List.of(getter, overload, extraMethod, extensionConstructor));
        if (scenario == RegistryCase.RESETTABLE) incomingMethods.add(clearField("clearRegistry", extensionField));
        if (scenario == RegistryCase.NULL_INITIALIZER) incomingMethods.add(clearField("<clinit>", extensionField));
        else if (incomingInit) {
            incomingMethods.add(classInitializer(extensionField, scenario == RegistryCase.COPIED_EXTENSION_REGISTRY ? registry : "Z"));
        }
        var incoming = type(registry, List.of(extensionField, extraField), incomingMethods);
        var merged = merge("addMissingMethods", merge("addMissingFields", existing, incoming), incoming);
        var again = merge("addMissingMethods", merge("addMissingFields", merged, incoming), incoming);
        boolean morphe = "PATCHER_PACKAGE".equals("app.morphe.patcher");
        boolean needsFallback = IS_REVANCED_V21 && appGetter.equals("a") && existingInit && incomingInit
            && !sharedField && (scenario == RegistryCase.DIRECT || scenario == RegistryCase.GETTER_WITH_NEW_INSTANCE || factory);
        for (var result : List.of(merged, again)) {
            var direct = new HashSet<Method>();
            result.getDirectMethods().forEach(direct::add);
            check(direct.contains(original), "Lost the app's registry getter");
            check(direct.contains(getter) != morphe, "Bundle cannot call its zero-argument registry getter");
            if (!morphe) {
                var expected = getter;
                var actual = direct.stream().filter(expected::equals).findFirst().orElseThrow().getImplementation();
                if (needsFallback) {
                    var insns = new ArrayList<Instruction>();
                    actual.getInstructions().forEach(insns::add);
                    check(insns.size() == 5 && insns.get(0).getOpcode() == Opcode.SGET_OBJECT
                        && ((ReferenceInstruction) insns.get(0)).getReference().equals(extensionField)
                        && insns.get(1).getOpcode() == Opcode.IF_NEZ
                        && ((OffsetInstruction) insns.get(1)).getCodeOffset() == 6
                        && insns.get(2).getOpcode() == Opcode.INVOKE_STATIC
                        && ((ReferenceInstruction) insns.get(2)).getReference().equals(original)
                        && insns.get(3).getOpcode() == Opcode.MOVE_RESULT_OBJECT
                        && insns.get(4).getOpcode() == Opcode.RETURN_OBJECT,
                        "Expected the app getter only on the null return path");
                    for (int i : List.of(0, 1, 3, 4)) {
                        check(((OneRegisterInstruction) insns.get(i)).getRegisterA() == 0, "Wrong result register");
                    }
                } else {
                    check(instructions(actual).equals(instructions(getter.getImplementation())),
                        "Rewrote a getter without a proven conflict: " + scenario);
                }
            }
            check(direct.contains(overload) != morphe, "Unexpected registry getter overload");
            check(direct.contains(extraMethod) != morphe, "Unexpected unrelated method on registry");
            check(fields(result).contains(extraField) != morphe, "Unexpected unrelated field on registry");
            check(direct.stream().anyMatch(m -> m.getName().equals("<clinit>")) == (existingInit || incomingInit && !morphe),
                "Unexpected initializer in emitted methods");
        }
    }
    private static void verifyLibraryCollision(String descriptor, boolean appOwned) throws Exception {
        var existing = type(descriptor, List.of(), List.of(
            method(descriptor, "writeTo", "V", "Laxmu;"),
            method(descriptor, "writeTo", "V", "Ljava/io/OutputStream;")));
        var incoming = type(descriptor, List.of(field(descriptor, "extensionField", 1)), List.of(
            method(descriptor, "writeTo", "V", "Lcom/google/protobuf/CodedOutputStream;"),
            method(descriptor, "writeTo", "V", "Ljava/io/OutputStream;")));
        check(methods(merge("addMissingMethods", existing, incoming)).size() == (appOwned ? 2 : 3),
            "Unexpected writeTo overloads on " + descriptor);
        check(fields(merge("addMissingFields", existing, incoming)).isEmpty() == appOwned,
            "Unexpected extension fields on " + descriptor);
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("fields")) verifyFields();
        if (args.length == 0 || args[0].equals("methods")) verifyMethods();
        if (args.length == 0) {
            boolean morphe = "PATCHER_PACKAGE".equals("app.morphe.patcher");
            verifyRegistryAlias("a", true, true, false);
            verifyRegistryAlias("a", true, false, false);
            verifyRegistryAlias("a", false, true, false);
            verifyRegistryAlias("a", false, false, false);
            verifyRegistryAlias("a", true, true, true);
            verifyRegistryAlias("a", true, true, false, RegistryCase.FACTORY);
            verifyRegistryAlias("a", true, true, false, RegistryCase.FACTORY_WITH_NULL_CACHE);
            verifyRegistryAlias("a", true, true, false, RegistryCase.FACTORY_WITH_MUTABLE_CACHE);
            verifyRegistryAlias("a", true, true, false, RegistryCase.MUTABLE_APP_CACHE);
            verifyRegistryAlias("a", true, true, false, RegistryCase.RESETTABLE);
            verifyRegistryAlias("a", true, true, false, RegistryCase.HANDLES_NULL);
            verifyRegistryAlias("a", true, true, false, RegistryCase.AMBIGUOUS);
            verifyRegistryAlias("a", true, true, false, RegistryCase.INCIDENTAL_READ);
            verifyRegistryAlias("a", true, true, false, RegistryCase.CLEARS_FIELD);
            verifyRegistryAlias("a", true, true, false, RegistryCase.NULL_INITIALIZER);
            verifyRegistryAlias("a", true, true, false, RegistryCase.COPIED_APP_REGISTRY);
            verifyRegistryAlias("a", true, true, false, RegistryCase.COPIED_EXTENSION_REGISTRY);
            verifyRegistryAlias("newInstance", true, true, false, RegistryCase.FACTORY);
            verifyRegistryAlias("a", true, true, false, RegistryCase.GETTER_WITH_NEW_INSTANCE);
            verifyRegistryAlias("getGeneratedRegistry", true, true, false);
            verifyLibraryCollision("Lcom/google/protobuf/MessageLite;", morphe);
            verifyLibraryCollision("Lcom/google/protos/youtube/api/innertube/StreamingDataOuterClass$StreamingData;", morphe);
            verifyLibraryCollision("Lcom/google/protobufextras/MessageLite;", false);
        }
        System.out.println("PASS: incoming fields/methods, existing members, overloads and repeated merges");
    }
}
