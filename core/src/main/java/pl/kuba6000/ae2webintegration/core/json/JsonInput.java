package pl.kuba6000.ae2webintegration.core.json;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Generate a reusable JSON shape validator for an object also read outside HTTP requests. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface JsonInput {}
