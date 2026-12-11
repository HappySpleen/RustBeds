package me.happy.rustbeds.utils;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Paper 26.3 and 26.4 have no cancellable event for StrawBedBlock.destroyOnLeave: it calls
 * setBlockAndUpdate(AIR) directly. Append a positional layer to just its sampler,
 * preserving vanilla wake, the other BedRule fields, and every other sampler.
 */
final class StrawBedWakeProtection {
    private final Object strawRule;
    private final Method getHandle;
    private final Method getAttributes;
    private final Method setAttributes;
    private final Constructor<?> attributeSystem;
    private final Field samplers;
    private final Field baseValue;
    private final Field layers;
    private final Class<?> constantLayer;
    private final Class<?> positionalLayer;
    private final Method x;
    private final Method y;
    private final Method z;
    private final Constructor<?> bedRule;
    private final Method canSleep;
    private final Method canSetSpawn;
    private final Method destroyOnUse;
    private final Method destroyOnLeave;
    private final Method errorMessage;
    private final Map<World, Installed> installed = new HashMap<>();

    StrawBedWakeProtection() throws ReflectiveOperationException {
        String attributes = "net.minecraft.world.attribute.";
        strawRule = Class.forName(attributes + "EnvironmentAttributes").getField("STRAW_BED_RULE").get(null);
        Class<?> serverLevel = Class.forName("net.minecraft.server.level.ServerLevel");
        // Sleep wear distinguishes automatic wake from manual exit through this native path.
        serverLevel.getDeclaredMethod("wakeUpAllPlayers");
        Class.forName("net.minecraft.world.level.block.AbstractBedBlock").getMethod("onStopSleeping",
                Class.forName("net.minecraft.world.level.Level"), Class.forName("net.minecraft.core.BlockPos"));
        getHandle = Class.forName("org.bukkit.craftbukkit.CraftWorld").getMethod("getHandle");
        Class<?> system = Class.forName(attributes + "EnvironmentAttributeSystem");
        getAttributes = serverLevel.getMethod("environmentAttributes");
        setAttributes = serverLevel.getMethod("setEnvironmentAttributes", system);
        attributeSystem = system.getDeclaredConstructor(Map.class);
        attributeSystem.setAccessible(true);
        samplers = field(system, "attributeSamplers");
        Class<?> sampler = Class.forName(attributes + "EnvironmentAttributeSystem$ValueSampler");
        baseValue = field(sampler, "baseValue");
        layers = field(sampler, "layers");
        constantLayer = Class.forName(attributes + "EnvironmentAttributeLayer$Constant");
        positionalLayer = Class.forName(attributes + "EnvironmentAttributeLayer$Positional");
        Class<?> vector = Class.forName("net.minecraft.world.phys.Vec3");
        x = vector.getMethod("x");
        y = vector.getMethod("y");
        z = vector.getMethod("z");
        Class<?> rule = Class.forName(attributes + "BedRule");
        Class<?> ruleCondition = Class.forName(attributes + "BedRule$Rule");
        bedRule = rule.getConstructor(ruleCondition, ruleCondition, boolean.class, boolean.class, java.util.Optional.class);
        canSleep = rule.getMethod("canSleep");
        canSetSpawn = rule.getMethod("canSetSpawn");
        destroyOnUse = rule.getMethod("destroyOnUse");
        destroyOnLeave = rule.getMethod("destroyOnLeave");
        errorMessage = rule.getMethod("errorMessage");
    }

    void install(World world, Predicate<Block> registered) throws ReflectiveOperationException {
        Object level = getHandle.invoke(world);
        Object original = getAttributes.invoke(level);
        Installed existing = installed.get(world);
        if (existing != null && existing.replacement() == original) {
            return;
        }

        Map<Object, Object> previousSamplers = samplers(original);
        Object previous = previousSamplers.get(strawRule);
        List<Object> ruleLayers = new ArrayList<>();
        if (previous != null) {
            Object base = baseValue.get(previous);
            ruleLayers.add(layer(constantLayer, args -> base));
            ruleLayers.addAll((List<?>) layers.get(previous));
        }
        ruleLayers.add(layer(positionalLayer, args -> {
            Object rule = args[0];
            if (!(boolean) destroyOnLeave.invoke(rule) || !Bukkit.isPrimaryThread()) {
                return rule;
            }
            Object position = args[1];
            int blockX = coordinate(x, position);
            int blockZ = coordinate(z, position);
            if (!world.isChunkLoaded(blockX >> 4, blockZ >> 4)
                    || !registered.test(world.getBlockAt(blockX, coordinate(y, position), blockZ))) {
                return rule;
            }
            return bedRule.newInstance(canSleep.invoke(rule), canSetSpawn.invoke(rule),
                    destroyOnUse.invoke(rule), false, errorMessage.invoke(rule));
        }));

        Object replacement = attributeSystem.newInstance(Map.of(strawRule, ruleLayers));
        previousSamplers.forEach(samplers(replacement)::putIfAbsent);
        // Check the baked sampler before publishing it. A missing sampler would silently use the
        // vanilla default, which removes a mat directly during wake.
        if (!samplers(replacement).containsKey(strawRule)) {
            throw new IllegalStateException("Paper did not install the positional Straw Bed sampler");
        }
        setAttributes.invoke(level, replacement);
        installed.put(world, new Installed(level, original, replacement));
    }

    void uninstall(World world) throws ReflectiveOperationException {
        Installed entry = installed.remove(world);
        if (entry != null && getAttributes.invoke(entry.level()) == entry.replacement()) {
            setAttributes.invoke(entry.level(), entry.original());
        }
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @SuppressWarnings("unchecked")
    private Map<Object, Object> samplers(Object system) throws IllegalAccessException {
        return (Map<Object, Object>) samplers.get(system);
    }

    private static int coordinate(Method getter, Object vector) throws ReflectiveOperationException {
        return (int) Math.floor((double) getter.invoke(vector));
    }

    private static Object layer(Class<?> type, Layer operation) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) ->
                operation.apply(args));
    }

    @FunctionalInterface
    private interface Layer {
        Object apply(Object[] args) throws ReflectiveOperationException;
    }

    private record Installed(Object level, Object original, Object replacement) {
    }
}
