package io.lumnik.hub.connector.csv;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.exceptions.KeepsPosition;

/** The rows of the folder are written, and what they changed could not be judged (#2856): the next run judges it with its own. */
final class FolderNotJudgedException extends ConnectorException implements AuthoredRunFailure, KeepsPosition {
    FolderNotJudgedException(RuntimeException cause) {
        super("the rows were written, and what they changed could not be told: the next run tells it ("
            + Jdbc.failureTextForReader("the judgement", cause) + ")", cause);
    }
}
