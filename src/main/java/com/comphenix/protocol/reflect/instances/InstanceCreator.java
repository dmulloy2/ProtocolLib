package com.comphenix.protocol.reflect.instances;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import com.comphenix.protocol.reflect.accessors.Accessors;
import com.comphenix.protocol.reflect.accessors.ConstructorAccessor;
import com.comphenix.protocol.reflect.accessors.MethodAccessor;

public final class InstanceCreator implements Supplier<Object> {
    private static final Set<Class<?>> BANNED_PARAMETERS = ConcurrentHashMap.newKeySet();

    static {
        try {
            BANNED_PARAMETERS.add(ByteBuffer.class);
            BANNED_PARAMETERS.add(FloatBuffer.class);
        } catch (Throwable ignored) {
        }
    }

    // Published atomically once a constructor or factory method is chosen, and refreshed when the settings of
    // DefaultInstances.DEFAULT change.
    private volatile ParamPlan paramPlan = null;
    private volatile boolean failed = false;

    private final Class<?> type;

    private InstanceCreator(Class<?> type) {
        this.type = type;
    }

    public static InstanceCreator forClass(Class<?> type) {
        if (type == null) {
            throw new IllegalArgumentException("Type cannot be null.");
        }

        return new InstanceCreator(type);
    }

    private Object createInstance(Class<?> clazz) {
        try {
            return DefaultInstances.DEFAULT.create(clazz);
        } catch (Exception ignored) {
            return null;
        }
    }

    private Object[] createParams(Class<?>[] paramTypes) {
        Object[] params = new Object[paramTypes.length];
        for (int i = 0; i < paramTypes.length; i++) {
            params[i] = createInstance(paramTypes[i]);
        }
        return params;
    }

    /**
     * A parameter whose default value is a new object every time, such as a list or a block position. Every instance
     * receives its own value, so that changing the value of one instance does not change another.
     */
    private static final class FreshValue {

        private final Class<?> type;

        private FreshValue(Class<?> type) {
            this.type = type;
        }
    }

    /**
     * The chosen constructor or factory method together with the value of every parameter: NULL, a value that every
     * instance receives, or a FreshValue for a value that is created for every instance. Published together so readers
     * never observe a constructor paired with parameters from another candidate. Holds as long as the settings of
     * DefaultInstances.DEFAULT stay as they were in the given revision, since the default values depend on them.
     */
    private static final class ParamPlan {

        private final ConstructorAccessor constructor;
        private final MethodAccessor factoryMethod;
        private final Class<?>[] paramTypes;
        private final Object[] values;
        private final int revision;

        private ParamPlan(ConstructorAccessor constructor, MethodAccessor factoryMethod, Class<?>[] paramTypes,
                Object[] values, int revision) {
            this.constructor = constructor;
            this.factoryMethod = factoryMethod;
            this.paramTypes = paramTypes;
            this.values = values;
            this.revision = revision;
        }
    }

    /**
     * Decide how every instance receives the default value of each parameter of the chosen constructor or factory
     * method, given the values it received when it was chosen.
     * <p>
     * Searching for a default value can take microseconds, mostly when there is none: a new BLOCK_CHANGE packet spent
     * that long on its block state, only to receive NULL. A parameter without a default value therefore keeps
     * receiving NULL, and a parameter whose default value is the same object every time, such as a boxed number, an
     * enum constant or an empty optional, keeps receiving that object. Only the other parameters are created again.
     */
    private Object[] planParams(Class<?>[] paramTypes, Object[] chosenParams) {
        Object[] values = new Object[paramTypes.length];
        for (int i = 0; i < paramTypes.length; i++) {
            Object again = createInstance(paramTypes[i]);
            if (chosenParams[i] == null && again == null) {
                values[i] = null;
            } else if (chosenParams[i] == again) {
                values[i] = again;
            } else {
                values[i] = new FreshValue(paramTypes[i]);
            }
        }
        return values;
    }

    private Object[] createParams(Object[] paramValues) {
        Object[] params = paramValues.clone();
        for (int i = 0; i < params.length; i++) {
            if (params[i] instanceof FreshValue) {
                params[i] = createInstance(((FreshValue) params[i]).type);
            }
        }
        return params;
    }

    /**
     * Rank the default values that a constructor or factory method received against those of the others with as many
     * parameters. One that received a value for every parameter ranks above one that received null, which can leave the
     * instance incomplete, such as the content of a new SYSTEM_CHAT packet. Then one that received more empty arrays,
     * collections, maps and optionals ranks higher, so that a new instance does not hold a made-up element, such as an
     * entry of a new PLAYER_INFO packet.
     */
    private static int rank(Object[] params) {
        boolean complete = true;
        int empty = 0;
        for (Object param : params) {
            if (param == null) {
                complete = false;
            } else if (isEmpty(param)) {
                empty++;
            }
        }
        // there are at most params.length empty values, so this is above every rank of values that contain null
        return complete ? params.length + 1 + empty : empty;
    }

    private static boolean isEmpty(Object value) {
        if (value instanceof Collection) {
            return ((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return ((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof Optional) {
            return !((Optional<?>) value).isPresent();
        }
        return value.getClass().isArray() && Array.getLength(value) == 0;
    }

    private boolean containsBannedParameter(Class<?>[] paramTypes) {
        for (Class<?> paramType : paramTypes) {
            if (BANNED_PARAMETERS.contains(paramType)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Object get() {
        ParamPlan plan = this.paramPlan;
        if (plan != null) {
            return invokeWithPlan(plan);
        }

        if (this.failed) {
            return null;
        }

        return initializeAndGet();
    }

    private Object invokeWithPlan(ParamPlan plan) {
        Object[] params;
        int revision = DefaultInstances.DEFAULT.getRevision();
        if (plan.revision == revision) {
            params = createParams(plan.values);
        } else {
            // the settings of DEFAULT changed, and so may have the default values
            params = createParams(plan.paramTypes);
            this.paramPlan = new ParamPlan(plan.constructor, plan.factoryMethod, plan.paramTypes,
                    planParams(plan.paramTypes, params), revision);
        }
        return plan.constructor != null ? plan.constructor.invoke(params) : plan.factoryMethod.invoke(null, params);
    }

    private synchronized Object initializeAndGet() {
        ParamPlan plan = this.paramPlan;
        if (plan != null) {
            return invokeWithPlan(plan);
        }

        if (this.failed) {
            return null;
        }

        // read before any default value is created, so that a change of the settings during the choice is noticed
        int revision = DefaultInstances.DEFAULT.getRevision();
        Object result = null;
        ConstructorAccessor chosenConstructor = null;
        Class<?>[] chosenParamTypes = null;
        Object[] chosenParams = null;
        int minCount = Integer.MAX_VALUE;
        int bestRank = -1;

        for (Constructor<?> testCtor : type.getDeclaredConstructors()) {
            Class<?>[] paramTypes = testCtor.getParameterTypes();
            if (paramTypes.length > minCount) {
                continue;
            }

            if (containsBannedParameter(paramTypes)) {
                continue;
            }

            Object[] testParams = createParams(paramTypes);

            // The JVM lists constructors in an unspecified order that can differ between runs. Among those with the
            // fewest parameters, keep the one whose default values rank best.
            int testRank = rank(testParams);
            if (paramTypes.length == minCount && testRank <= bestRank) {
                continue;
            }

            try {
                ConstructorAccessor testAccessor = Accessors.getConstructorAccessor(testCtor);
                result = testAccessor.invoke(testParams);
                chosenConstructor = testAccessor;
                chosenParamTypes = paramTypes;
                chosenParams = testParams;
                minCount = paramTypes.length;
                bestRank = testRank;
            } catch (Exception ignored) {
            }
        }

        if (result != null) {
            this.paramPlan = new ParamPlan(chosenConstructor, null, chosenParamTypes,
                    planParams(chosenParamTypes, chosenParams), revision);
            return result;
        }

        MethodAccessor chosenFactory = null;
        minCount = Integer.MAX_VALUE;
        bestRank = -1;

        for (Method testMethod : type.getDeclaredMethods()) {
            int modifiers = testMethod.getModifiers();
            if (!Modifier.isStatic(modifiers) || !Modifier.isPublic(modifiers)) {
                continue;
            }

            if (testMethod.getReturnType() != type) {
                continue;
            }

            Class<?>[] paramTypes = testMethod.getParameterTypes();
            if (paramTypes.length > minCount) {
                continue;
            }

            if (containsBannedParameter(paramTypes)) {
                continue;
            }

            Object[] testParams = createParams(paramTypes);

            // same preference as for the constructors
            int testRank = rank(testParams);
            if (paramTypes.length == minCount && testRank <= bestRank) {
                continue;
            }

            try {
                MethodAccessor testAccessor = Accessors.getMethodAccessor(testMethod);
                Object testResult = testAccessor.invoke(null, testParams);
                if (testResult == null) {
                    // this factory cannot create the instance, so it must neither replace one that did nor rule out
                    // one that ranks lower
                    continue;
                }

                result = testResult;
                chosenFactory = testAccessor;
                chosenParamTypes = paramTypes;
                chosenParams = testParams;
                minCount = paramTypes.length;
                bestRank = testRank;
            } catch (Exception ignored) {
            }
        }

        if (result == null) {
            this.failed = true;
        } else {
            this.paramPlan = new ParamPlan(null, chosenFactory, chosenParamTypes,
                    planParams(chosenParamTypes, chosenParams), revision);
        }

        return result;
    }
}
