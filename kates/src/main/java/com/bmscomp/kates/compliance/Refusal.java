package com.bmscomp.kates.compliance;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.DatabindException;

/**
 * A value the reference's own readers refuse, with the reason to show as it
 * is. Jackson adds the path as the exception leaves each enclosing value.
 */
final class Refusal extends DatabindException {

    Refusal(JsonParser parser, String reason) {
        super(parser, reason);
    }
}
