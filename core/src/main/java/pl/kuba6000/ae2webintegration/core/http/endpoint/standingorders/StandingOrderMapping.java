package pl.kuba6000.ae2webintegration.core.http.endpoint.standingorders;

import java.util.ArrayList;
import java.util.List;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import pl.kuba6000.ae2webintegration.core.api.CraftingOptions;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.standingorders.AmountPolicy;
import pl.kuba6000.ae2webintegration.core.standingorders.Condition;
import pl.kuba6000.ae2webintegration.core.standingorders.CpuTarget;
import pl.kuba6000.ae2webintegration.core.standingorders.CraftAction;
import pl.kuba6000.ae2webintegration.core.standingorders.InvalidStandingOrderException;
import pl.kuba6000.ae2webintegration.core.standingorders.InvalidStandingOrderException.Reason;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderDefinition;
import pl.kuba6000.ae2webintegration.core.standingorders.StockRatio;

/** Maps the typed API representation to the domain; domain limits are shared with persisted definitions. */
final class StandingOrderMapping {

    private StandingOrderMapping() {}

    static @NotNull StandingOrderDefinition decode(@NotNull StandingOrderJson.Definition body)
        throws InvalidStandingOrderException {
        return new StandingOrderDefinition(
            body.name(),
            body.enabled(),
            condition(body.trigger(), "trigger"),
            action(body.action(), "action"),
            body.cooldownSeconds());
    }

    static boolean matches(@NotNull StandingOrderDefinition current, @NotNull StandingOrderJson.Expected expected)
        throws InvalidStandingOrderException {
        return (expected.name() == null || expected.name()
            .equals(current.name())) && (expected.enabled() == null || expected.enabled() == current.enabled())
            && (expected.cooldownSeconds() == null || expected.cooldownSeconds() == current.cooldownSeconds())
            && (expected.trigger() == null
                || condition(expected.trigger(), "expected.trigger").equals(current.trigger()))
            && (expected.action() == null || action(expected.action(), "expected.action").equals(current.action()));
    }

    /** An unreadable order has no members to keep, so the caller must supply a complete definition. */
    static @NotNull StandingOrderDefinition merge(@Nullable StandingOrderDefinition current,
        @NotNull StandingOrderJson.Changes changes) throws InvalidStandingOrderException {
        if (current == null) {
            return decode(
                new StandingOrderJson.Definition(
                    required(changes.name(), "name"),
                    required(changes.enabled(), "enabled"),
                    required(changes.cooldownSeconds(), "cooldownSeconds"),
                    required(changes.trigger(), "trigger"),
                    required(changes.action(), "action")));
        }
        return new StandingOrderDefinition(
            changes.name() != null ? changes.name() : current.name(),
            changes.enabled() != null ? changes.enabled() : current.enabled(),
            changes.trigger() != null ? condition(changes.trigger(), "trigger") : current.trigger(),
            changes.action() != null ? action(changes.action(), "action") : current.action(),
            changes.cooldownSeconds() != null ? changes.cooldownSeconds() : current.cooldownSeconds());
    }

    static @NotNull StandingOrderJson.Definition encode(@NotNull StandingOrderDefinition definition) {
        return new StandingOrderJson.Definition(
            definition.name(),
            definition.enabled(),
            definition.cooldownSeconds(),
            json(definition.trigger()),
            json(definition.action()));
    }

    private static Condition condition(StandingOrderJson.Condition input, String path)
        throws InvalidStandingOrderException {
        Condition result = switch (input.type()) {
            case "stockBelow" -> new Condition.StockBelow(
                required(input.resource(), path + ".resource"),
                required(input.amount(), path + ".amount"));
            case "stockAtLeast" -> new Condition.StockAtLeast(
                required(input.resource(), path + ".resource"),
                required(input.amount(), path + ".amount"));
            case "stockRatioBelow", "stockRatioAtLeast" -> new Condition.StockComparison(
                required(input.resource(), path + ".resource"),
                ratio(input.reference(), input.numerator(), input.denominator(), path),
                input.type()
                    .equals("stockRatioAtLeast"));
            case "idlePlayerCpusAtLeast" -> new Condition.IdleCpusAtLeast(
                required(input.count(), path + ".count"),
                true);
            case "idleCpusAtLeast" -> new Condition.IdleCpusAtLeast(required(input.count(), path + ".count"));
            case "all" -> new Condition.All(conditions(required(input.children(), path + ".children"), path));
            case "any" -> new Condition.Any(conditions(required(input.children(), path + ".children"), path));
            case "not" -> new Condition.Not(condition(required(input.child(), path + ".child"), path + ".child"));
            default -> throw new InvalidStandingOrderException(Reason.UNKNOWN_KIND, path + ".type");
        };
        boolean stock = result instanceof Condition.StockBelow || result instanceof Condition.StockAtLeast;
        boolean relative = result instanceof Condition.StockComparison;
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

    private static List<Condition> conditions(List<StandingOrderJson.Condition> children, String path)
        throws InvalidStandingOrderException {
        List<Condition> result = new ArrayList<>(children.size());
        for (int index = 0; index < children.size(); index++) {
            result.add(condition(children.get(index), path + ".children[" + index + "]"));
        }
        return result;
    }

    private static CraftAction action(StandingOrderJson.Action input, String path)
        throws InvalidStandingOrderException {
        AmountPolicy amount = amount(input.amount(), path + ".amount");
        CraftingOptions options = new CraftingOptions(
            input.options()
                .lightMode(),
            input.options()
                .ignoreMissing());
        StandingOrderJson.Cpu cpu = input.cpu();
        CpuTarget target = switch (cpu.type()) {
            case "any" -> CpuTarget.any();
            case "machine", "machineOnly" -> CpuTarget.machines();
            case "specific" -> CpuTarget.specific(required(cpu.key(), path + ".cpu.key"));
            default -> throw new InvalidStandingOrderException(Reason.UNKNOWN_KIND, path + ".cpu.type");
        };
        unexpected(cpu.key(), target.cpu() != null, path + ".cpu.key");
        return new CraftAction(input.resource(), amount, options, target);
    }

    private static AmountPolicy amount(StandingOrderJson.Amount input, String path)
        throws InvalidStandingOrderException {
        AmountPolicy result = switch (input.type()) {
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

    private static StandingOrderJson.Condition json(Condition condition) {
        if (condition instanceof Condition.StockBelow below) {
            return new StandingOrderJson.Condition("stockBelow", below.resource(), below.amount(), null, null, null);
        } else if (condition instanceof Condition.StockAtLeast atLeast) {
            return new StandingOrderJson.Condition(
                "stockAtLeast",
                atLeast.resource(),
                atLeast.amount(),
                null,
                null,
                null);
        } else if (condition instanceof Condition.StockComparison compared) {
            StockRatio ratio = compared.ratio();
            return new StandingOrderJson.Condition(
                compared.atLeast() ? "stockRatioAtLeast" : "stockRatioBelow",
                compared.resource(),
                null,
                null,
                null,
                null,
                ratio.reference(),
                ratio.numerator(),
                ratio.denominator());
        } else if (condition instanceof Condition.IdleCpusAtLeast idle) {
            return new StandingOrderJson.Condition(
                idle.playerOnly() ? "idlePlayerCpusAtLeast" : "idleCpusAtLeast",
                null,
                null,
                idle.count(),
                null,
                null);
        } else if (condition instanceof Condition.All all) {
            return new StandingOrderJson.Condition("all", null, null, null, children(all.children()), null);
        } else if (condition instanceof Condition.Any any) {
            return new StandingOrderJson.Condition("any", null, null, null, children(any.children()), null);
        } else if (condition instanceof Condition.Not not) {
            return new StandingOrderJson.Condition("not", null, null, null, null, json(not.child()));
        }
        throw new IllegalStateException("Unsupported condition " + condition.getClass());
    }

    private static List<StandingOrderJson.Condition> children(List<Condition> children) {
        List<StandingOrderJson.Condition> result = new ArrayList<>(children.size());
        for (Condition child : children) result.add(json(child));
        return result;
    }

    private static StandingOrderJson.Action json(CraftAction action) {
        return new StandingOrderJson.Action(
            action.resource(),
            json(action.amount()),
            json(action.options()),
            json(action.cpu()));
    }

    private static StandingOrderJson.Amount json(AmountPolicy policy) {
        if (policy instanceof AmountPolicy.Fixed fixed) {
            return new StandingOrderJson.Amount("fixed", fixed.batch(), null, null, null, null, null);
        } else if (policy instanceof AmountPolicy.FillTo fillTo) {
            return new StandingOrderJson.Amount("fillTo", null, fillTo.target(), fillTo.maxBatch(), null, null, null);
        } else if (policy instanceof AmountPolicy.FillToRatio relative) {
            StockRatio ratio = relative.ratio();
            return new StandingOrderJson.Amount(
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

    private static StandingOrderJson.Options json(CraftingOptions options) {
        return new StandingOrderJson.Options(options.lightMode(), options.ignoreMissing());
    }

    private static StandingOrderJson.Cpu json(CpuTarget target) {
        return target.cpu() == null ? new StandingOrderJson.Cpu(target.machine() ? "machine" : "any", null)
            : new StandingOrderJson.Cpu("specific", target.cpu());
    }
}
