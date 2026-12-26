package pl.kuba6000.ae2webintegration.core.standingorders;

import java.util.ArrayList;
import java.util.List;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import pl.kuba6000.ae2webintegration.core.api.CraftingOptions;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.standingorders.InvalidStandingOrderException.Reason;

/** Converts between domain objects and the JSON representation used by both HTTP and SQLite. */
public final class StandingOrderMapping {

    private StandingOrderMapping() {}

    public static @NotNull StandingOrderDefinition decode(@NotNull StandingOrderData.Definition body)
        throws InvalidStandingOrderException {
        StandingOrderDefinition definition = new StandingOrderDefinition(
            body.name(),
            body.enabled(),
            condition(body.trigger(), "trigger"),
            action(body.action(), "action"),
            body.cooldownSeconds());
        StandingOrderValidator.validate(definition);
        return definition;
    }

    public static boolean matches(@NotNull StandingOrderDefinition current,
        @NotNull StandingOrderData.Expected expected) throws InvalidStandingOrderException {
        return (expected.name() == null || expected.name()
            .equals(current.name())) && (expected.enabled() == null || expected.enabled() == current.enabled())
            && (expected.cooldownSeconds() == null || expected.cooldownSeconds() == current.cooldownSeconds())
            && (expected.trigger() == null
                || condition(expected.trigger(), "expected.trigger").equals(current.trigger()))
            && (expected.action() == null || action(expected.action(), "expected.action").equals(current.action()));
    }

    /** An unreadable order has no members to keep, so the caller must supply a complete definition. */
    public static @NotNull StandingOrderDefinition merge(@Nullable StandingOrderDefinition current,
        @NotNull StandingOrderData.Changes changes) throws InvalidStandingOrderException {
        if (current == null) {
            return decode(
                new StandingOrderData.Definition(
                    required(changes.name(), "name"),
                    required(changes.enabled(), "enabled"),
                    required(changes.cooldownSeconds(), "cooldownSeconds"),
                    required(changes.trigger(), "trigger"),
                    required(changes.action(), "action")));
        }
        StandingOrderDefinition definition = new StandingOrderDefinition(
            changes.name() != null ? changes.name() : current.name(),
            changes.enabled() != null ? changes.enabled() : current.enabled(),
            changes.trigger() != null ? condition(changes.trigger(), "trigger") : current.trigger(),
            changes.action() != null ? action(changes.action(), "action") : current.action(),
            changes.cooldownSeconds() != null ? changes.cooldownSeconds() : current.cooldownSeconds());
        if (changes.trigger() == null && changes.action() == null) StandingOrderValidator.validateSettings(definition);
        else StandingOrderValidator.validate(definition);
        return definition;
    }

    public static @NotNull StandingOrderData.Definition encode(@NotNull StandingOrderDefinition definition) {
        return new StandingOrderData.Definition(
            definition.name(),
            definition.enabled(),
            definition.cooldownSeconds(),
            json(definition.trigger()),
            json(definition.action()));
    }

    private static Condition condition(@Nullable StandingOrderData.Condition value, String path)
        throws InvalidStandingOrderException {
        StandingOrderData.Condition input = required(value, path);
        Condition result = switch (required(input.type(), path + ".type")) {
            case "stockAtLeast" -> new Condition.StockAtLeast(
                required(input.resource(), path + ".resource"),
                required(input.amount(), path + ".amount"));
            case "stockRatioAtLeast" -> new Condition.StockRatioAtLeast(
                required(input.resource(), path + ".resource"),
                ratio(input.reference(), input.numerator(), input.denominator(), path));
            case "idlePlayerCpusAtLeast" -> new Condition.IdleCpusAtLeast(
                required(input.count(), path + ".count"),
                true);
            case "idleCpusAtLeast" -> new Condition.IdleCpusAtLeast(required(input.count(), path + ".count"));
            case "all" -> new Condition.All(conditions(required(input.children(), path + ".children"), path));
            case "any" -> new Condition.Any(conditions(required(input.children(), path + ".children"), path));
            case "not" -> new Condition.Not(condition(input.child(), path + ".child"));
            default -> throw new InvalidStandingOrderException(Reason.UNKNOWN_KIND, path + ".type");
        };
        boolean stock = result instanceof Condition.StockAtLeast;
        boolean relative = result instanceof Condition.StockRatioAtLeast;
        checkRatioFields(input.reference(), input.numerator(), input.denominator(), relative, path);
        unexpected(input.resource(), stock || relative, path + ".resource");
        unexpected(input.amount(), stock, path + ".amount");
        unexpected(input.count(), result instanceof Condition.IdleCpusAtLeast, path + ".count");
        unexpected(
            input.children(),
            result instanceof Condition.All || result instanceof Condition.Any,
            path + ".children");
        unexpected(input.child(), result instanceof Condition.Not, path + ".child");
        return result;
    }

    private static List<Condition> conditions(List<StandingOrderData.Condition> children, String path)
        throws InvalidStandingOrderException {
        List<Condition> result = new ArrayList<>(children.size());
        for (int index = 0; index < children.size(); index++) {
            result.add(condition(children.get(index), path + ".children[" + index + "]"));
        }
        return result;
    }

    private static CraftAction action(StandingOrderData.Action input, String path)
        throws InvalidStandingOrderException {
        StableKey resource = required(input.resource(), path + ".resource");
        AmountPolicy amount = amount(input.amount(), path + ".amount");
        StandingOrderData.Options options = required(input.options(), path + ".options");
        StandingOrderData.Cpu cpu = required(input.cpu(), path + ".cpu");
        CpuTarget target = switch (required(cpu.type(), path + ".cpu.type")) {
            case "any" -> CpuTarget.any();
            case "machine" -> CpuTarget.machines();
            case "specific" -> CpuTarget.specific(required(cpu.key(), path + ".cpu.key"));
            default -> throw new InvalidStandingOrderException(Reason.UNKNOWN_KIND, path + ".cpu.type");
        };
        unexpected(cpu.key(), target.cpu() != null, path + ".cpu.key");
        return new CraftAction(
            resource,
            amount,
            new CraftingOptions(options.lightMode(), options.ignoreMissing()),
            target);
    }

    private static AmountPolicy amount(@Nullable StandingOrderData.Amount value, String path)
        throws InvalidStandingOrderException {
        StandingOrderData.Amount input = required(value, path);
        AmountPolicy result = switch (required(input.type(), path + ".type")) {
            case "fixed" -> new AmountPolicy.Fixed(required(input.batch(), path + ".batch"));
            case "fillToRatio" -> new AmountPolicy.FillToRatio(
                ratio(input.reference(), input.numerator(), input.denominator(), path),
                required(input.maxBatch(), path + ".maxBatch"));
            case "fillTo" -> new AmountPolicy.FillTo(
                required(input.target(), path + ".target"),
                required(input.maxBatch(), path + ".maxBatch"));
            default -> throw new InvalidStandingOrderException(Reason.UNKNOWN_KIND, path + ".type");
        };
        unexpected(input.batch(), result instanceof AmountPolicy.Fixed, path + ".batch");
        unexpected(input.target(), result instanceof AmountPolicy.FillTo, path + ".target");
        boolean relative = result instanceof AmountPolicy.FillToRatio;
        checkRatioFields(input.reference(), input.numerator(), input.denominator(), relative, path);
        unexpected(input.maxBatch(), relative || result instanceof AmountPolicy.FillTo, path + ".maxBatch");
        return result;
    }

    private static StockRatio ratio(@Nullable StableKey reference, @Nullable Long numerator, @Nullable Long denominator,
        String path) throws InvalidStandingOrderException {
        return new StockRatio(
            required(reference, path + ".reference"),
            required(numerator, path + ".numerator"),
            required(denominator, path + ".denominator"));
    }

    private static void checkRatioFields(@Nullable StableKey reference, @Nullable Long numerator,
        @Nullable Long denominator, boolean allowed, String path) throws InvalidStandingOrderException {
        unexpected(reference, allowed, path + ".reference");
        unexpected(numerator, allowed, path + ".numerator");
        unexpected(denominator, allowed, path + ".denominator");
    }

    private static <T> @NotNull T required(@Nullable T value, String path) throws InvalidStandingOrderException {
        if (value == null) throw new InvalidStandingOrderException(Reason.MISSING_FIELD, path);
        return value;
    }

    private static void unexpected(@Nullable Object value, boolean allowed, String path)
        throws InvalidStandingOrderException {
        if (value != null && !allowed) throw new InvalidStandingOrderException(Reason.UNKNOWN_FIELD, path);
    }

    private static StandingOrderData.Condition json(Condition condition) {
        if (condition instanceof Condition.StockAtLeast atLeast) {
            return new StandingOrderData.Condition(
                "stockAtLeast",
                atLeast.resource(),
                atLeast.amount(),
                null,
                null,
                null);
        } else if (condition instanceof Condition.StockRatioAtLeast compared) {
            StockRatio ratio = compared.ratio();
            return new StandingOrderData.Condition(
                "stockRatioAtLeast",
                compared.resource(),
                null,
                null,
                null,
                null,
                ratio.reference(),
                ratio.numerator(),
                ratio.denominator());
        } else if (condition instanceof Condition.IdleCpusAtLeast idle) {
            return new StandingOrderData.Condition(
                idle.playerOnly() ? "idlePlayerCpusAtLeast" : "idleCpusAtLeast",
                null,
                null,
                idle.count(),
                null,
                null);
        } else if (condition instanceof Condition.All all) {
            return new StandingOrderData.Condition("all", null, null, null, children(all.children()), null);
        } else if (condition instanceof Condition.Any any) {
            return new StandingOrderData.Condition("any", null, null, null, children(any.children()), null);
        } else if (condition instanceof Condition.Not not) {
            return new StandingOrderData.Condition("not", null, null, null, null, json(not.child()));
        }
        throw new IllegalStateException("Unsupported condition " + condition.getClass());
    }

    private static List<StandingOrderData.Condition> children(List<Condition> children) {
        List<StandingOrderData.Condition> result = new ArrayList<>(children.size());
        for (Condition child : children) result.add(json(child));
        return result;
    }

    private static StandingOrderData.Action json(CraftAction action) {
        return new StandingOrderData.Action(
            action.resource(),
            json(action.amount()),
            json(action.options()),
            json(action.cpu()));
    }

    private static StandingOrderData.Amount json(AmountPolicy policy) {
        if (policy instanceof AmountPolicy.Fixed fixed) {
            return new StandingOrderData.Amount("fixed", fixed.batch(), null, null, null, null, null);
        } else if (policy instanceof AmountPolicy.FillTo fillTo) {
            return new StandingOrderData.Amount("fillTo", null, fillTo.target(), fillTo.maxBatch(), null, null, null);
        } else if (policy instanceof AmountPolicy.FillToRatio relative) {
            StockRatio ratio = relative.ratio();
            return new StandingOrderData.Amount(
                "fillToRatio",
                null,
                null,
                relative.maxBatch(),
                ratio.reference(),
                ratio.numerator(),
                ratio.denominator());
        }
        throw new IllegalStateException("Unsupported amount policy " + policy.getClass());
    }

    private static StandingOrderData.Options json(CraftingOptions options) {
        return new StandingOrderData.Options(options.lightMode(), options.ignoreMissing());
    }

    private static StandingOrderData.Cpu json(CpuTarget target) {
        return target.cpu() == null ? new StandingOrderData.Cpu(target.machine() ? "machine" : "any", null)
            : new StandingOrderData.Cpu("specific", target.cpu());
    }
}
