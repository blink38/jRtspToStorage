package org.jrtsptostorage.config;

import java.util.List;

/** Thrown at startup when the configuration breaks one or more rules. */
public class InvalidConfigurationException extends RuntimeException {

    private final List<String> errors;

    public InvalidConfigurationException(List<String> errors) {
        super("Invalid configuration:\n - " + String.join("\n - ", errors));
        this.errors = List.copyOf(errors);
    }

    public List<String> getErrors() {
        return errors;
    }
}
