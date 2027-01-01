package io.lumnik.hub.ask;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Every fixed sentence the ask door serves in place of a phrased answer — abstentions, guard refusals,
 * the zero-row caveat — in the language the calling surface named (#915). French or English; an absent,
 * unknown or unsupported {@code lang} gets English, the sentence this door always served.
 *
 * <p>These sentences are text only. An abstention is recognised by {@code AskResult.abstained}, never by
 * what its words say, so a translation cannot break a grader.
 */
final class AskSentences {

    /** The "known: …" lists are cut here so a wide card cannot bloat a message. */
    private static final int MAX_SHOWN = 12;

    /**
     * #2300: the card's words after an Entity's formula, the model's reading of what {@link #composedSum} refuses:
     * computed on each row, never added nor averaged over rows.
     */
    static final String ROW_FORMULA = " — computed on each row from the columns it names; never added or averaged over "
        + "rows";

    /**
     * #2304: the card's words after a metric's periods entry formula, the model's reading of what
     * {@link #periodFormulaSum} refuses: a metric's row is a group, the formula computed for it from its two windows.
     */
    static final String GROUP_FORMULA = " — computed for each group from its two windows; never added or averaged over "
        + "groups";

    private AskSentences() {}

    private static boolean french(String lang) {
        return lang != null && "fr".equals(Locale.forLanguageTag(lang).getLanguage());
    }

    private static String pick(String lang, String en, String fr) {
        return french(lang) ? fr : en;
    }

    static String noSchema(String lang) {
        return pick(lang,
            "I have no data declared for this scope yet, so I can't answer that. Ingest a source for this scope first.",
            "Aucune donnée n'est encore déclarée pour ce périmètre, je ne peux donc pas répondre. "
                + "Ingérez d'abord une source pour ce périmètre.");
    }

    static String cannotAnswer(String lang) {
        return pick(lang,
            "I can't answer that from the data available for this scope — the question doesn't map to the declared schema.",
            "Je ne peux pas répondre à partir des données disponibles pour ce périmètre — "
                + "la question ne correspond pas au schéma déclaré.");
    }

    /** @see AbstentionGuard#signpost */
    static String lifecycleSignpost(String lang) {
        return pick(lang,
            " This scope does declare a lifecycle for its documents, and a question about why one"
                + " cannot move on is answered from that declaration rather than from the data — which is"
                + " what this door reads.",
            " Ce périmètre déclare un cycle de vie pour ses documents : la réponse à une question sur ce qui bloque "
                + "l'un d'eux se trouve dans cette déclaration, non dans les données — et seules les données sont lues ici.");
    }

    /** @see AbstentionGuard#signpost */
    static String conflictsSignpost(String lang) {
        return pick(lang,
            " Where this scope's entities record source conflicts or lookup ambiguities, it is written row by"
                + " row, on each fused record, in a conflicts ledger that is deliberately not part of the schema above.",
            " Lorsque les entités de ce périmètre enregistrent des conflits de sources ou des ambiguïtés de recherche, "
                + "ils sont consignés ligne par ligne, sur chaque fiche fusionnée, dans un registre de conflits "
                + "qui ne fait volontairement pas partie du schéma ci-dessus.");
    }

    /** A follow-up the previous question cannot resolve, or whose resolution was not trusted (#1096). */
    static String followUpUnresolved(String lang) {
        return pick(lang,
            "I couldn't tie this question to the previous one. Ask it in full, with the value or the name it refers to.",
            "Je n'ai pas pu rattacher cette question à la précédente. Posez-la en entier, avec la valeur ou le nom "
                + "auquel elle renvoie.");
    }

    static String couldNotTranslate(String lang) {
        return pick(lang,
            "I couldn't translate that into a safe query.",
            "Je n'ai pas pu traduire cela en requête sûre.");
    }

    static String zeroRows(String lang) {
        return pick(lang,
            "The query returned no rows. That can mean there are genuinely none, or that the query did not "
                + "capture your question — verify the SQL before reporting that there are none.",
            "La requête n'a renvoyé aucune ligne. Il peut n'y en avoir réellement aucune, ou la requête n'a pas "
                + "saisi votre question — vérifiez le SQL avant d'affirmer qu'il n'y en a pas.");
    }

    /** #1982: a count of 0, or an aggregate over no row — the zero-row caveat for a query that returns one row. */
    static String nothingCounted(String lang) {
        return pick(lang,
            "The query returned 0 or no value. That may be the true answer, or the query did not capture your "
                + "question — verify the SQL before relying on it.",
            "La requête a renvoyé 0 ou aucune valeur. C'est peut-être la vraie réponse, ou la requête n'a pas saisi "
                + "votre question — vérifiez le SQL avant de vous y fier.");
    }

    /** #2842: {@link #nothingCounted}, for a query that wrote its « no » itself. */
    static String answeredNo(String lang) {
        return pick(lang,
            "The query found nothing. There may really be none, or the query did not capture your question (a name "
                + "written with other accents, for example) — verify the SQL before relying on it.",
            "La requête n'a rien trouvé. Il n'y en a peut-être vraiment aucun, ou la requête n'a pas saisi votre "
                + "question (un nom écrit avec d'autres accents, par exemple) — vérifiez le SQL avant de vous y fier.");
    }

    static String unbackedAnswer(String lang) {
        return pick(lang,
            "The phrased answer stated a figure these rows do not back, so it is withheld. "
                + "The rows and the SQL below are the answer.",
            "La réponse rédigée citait un chiffre que ces lignes ne confirment pas ; elle est donc retenue. "
                + "Les lignes et le SQL ci-dessous font foi.");
    }

    /**
     * Leads the answer, written by the code after the figures check: K and N are the code's numbers, not cells.
     * {@code capped}: the query stopped at its LIMIT, so N is a floor.
     */
    static String phrasingSample(String lang, int shown, int total, boolean capped) {
        return capped
            ? pick(lang,
                "The answer summarises the first " + shown + " of at least " + total + " rows.",
                "La réponse résume les " + shown + " premières lignes parmi au moins " + total + " lignes.")
            : pick(lang,
                "The answer summarises the first " + shown + " of the " + total + " rows returned.",
                "La réponse résume les " + shown + " premières lignes parmi les " + total + " lignes renvoyées.");
    }

    /** The query returned as many rows as its LIMIT allows: there may be more, whatever the model read. */
    static String queryCapped(String lang, int limit) {
        return pick(lang,
            "The SQL query stops at " + limit + " rows: there may be more.",
            "La requête SQL s'arrête à " + limit + " lignes : il peut y en avoir davantage.");
    }

    /** The model did not write the answer (timeout, error, output limit): the query ran, so its rows and SQL are the result. */
    static String phrasingFailed(String lang) {
        return pick(lang,
            "The model could not write the answer. The SQL ran and its rows were returned: "
                + "the rows and the SQL below are the result.",
            "Le modèle n'a pas pu rédiger la réponse. La requête SQL a bien été exécutée et ses lignes sont renvoyées : "
                + "les lignes et le SQL ci-dessous font foi.");
    }

    /** The result passed Ask's byte cap (#2090): no row is read, and none is shown. */
    static String resultTooLarge(String lang) {
        return pick(lang,
            "The result of this query is too large to read. Ask for fewer rows or shorter columns.",
            "Le résultat de cette requête est trop volumineux pour être lu. Demandez moins de lignes ou des colonnes plus courtes.");
    }

    static String queryRefused(String lang, String rootMessage) {
        return pick(lang,
            "I couldn't run that query — the database refused it: " + rootMessage
                + " The SQL is below; if it looks wrong for this scope, re-run discovery.",
            "Je n'ai pas pu exécuter cette requête — la base l'a refusée : " + rootMessage
                + " Le SQL figure ci-dessous ; s'il semble erroné pour ce périmètre, relancez la découverte.");
    }

    static String leak(String lang, String table, List<String> declaredTables) {
        String declared = listed(lang, declaredTables);
        return pick(lang,
            "I won't run this: '" + table + "' is not a table in this scope (declared: " + declared
                + "). The query may only read the tables this scope declares.",
            "Je n'exécuterai pas cette requête : « " + table + " » n'est pas une table de ce périmètre (déclarées : "
                + declared + "). La requête ne peut pas lire de données hors du périmètre déclaré de ce métier.");
    }

    /** #2062: a hub table the query names in a way the hub cannot read through the scope's columns. */
    static String unreadableRelation(String lang, String table) {
        return pick(lang,
            "I won't run this: the query names '" + table + "' in a way I cannot check against this scope's columns. "
                + "Ask again, naming the columns you want.",
            "Je n'exécuterai pas cette requête : elle nomme « " + table + " » d'une façon que je ne peux pas vérifier "
                + "contre les colonnes de ce périmètre. Reformulez en nommant les colonnes voulues.");
    }

    /** #2841: {@code asked} opens a date on one side, and the query bounds it otherwise. */
    static String openDateBounded(String lang, OpenDates.Open asked) {
        String words = asked.written();
        if (asked.side() == OpenDates.Side.FROM)
            return pick(lang,
                "I won't run this: '" + words + "' has a first day and no last one, and the query bounds the dates "
                    + "otherwise. Ask with both dates: 'from " + asked.bound() + " to [date]'.",
                "Je n'exécuterai pas cette requête : « " + words + " » a un premier jour et pas de dernier, et la requête "
                    + "borne les dates autrement. Donnez les deux dates : « du " + asked.bound() + " au [date] ».");
        LocalDate last = asked.bound().minusDays(1);
        return pick(lang,
            "I won't run this: '" + words + "' has a last day and no first one, and the query bounds the dates "
                + "otherwise. Ask with both dates: 'from [date] to " + last + "'.",
            "Je n'exécuterai pas cette requête : « " + words + " » a un dernier jour et pas de premier, et la requête "
                + "borne les dates autrement. Donnez les deux dates : « du [date] au " + last + " ».");
    }

    /** #1974: a distance measured from something no point of this scope declares. */
    static String notADeclaredPoint(String lang) {
        return pick(lang,
            "I won't run this: a distance is measured from a point this scope declares, latitude then longitude, "
                + "or from coordinates typed in the question.",
            "Je n'exécuterai pas cette requête : une distance se mesure depuis un point déclaré dans ce périmètre, "
                + "latitude puis longitude, ou depuis des coordonnées écrites dans la question.");
    }

    /** #1977: a latitude or a longitude compared with a number the question does not contain. */
    static String coordinateNotTyped(String lang) {
        return pick(lang,
            "I won't run this: the query compares a latitude or a longitude with a number your question does not "
                + "contain. Type that number in the question (north of latitude 45.75), or ask for a distance from a "
                + "row that has a point.",
            "Je n'exécuterai pas cette requête : elle compare une latitude ou une longitude à un nombre absent de votre "
                + "question. Écrivez ce nombre dans la question (au nord de la latitude 45.75), ou demandez une distance "
                + "depuis une ligne qui a un point.");
    }

    /** #1977: a distance written by hand — a point's column inside a trigonometric function. */
    static String distanceByHand(String lang) {
        return pick(lang,
            "I won't run this: the query computes a distance by hand. Ask for a distance from a row that has a point, "
                + "or from coordinates typed in the question, and the hub measures it.",
            "Je n'exécuterai pas cette requête : elle calcule une distance à la main. Demandez une distance depuis une "
                + "ligne qui a un point, ou depuis des coordonnées écrites dans la question, et le hub la mesure.");
    }

    /** #1974: a centre the question did not type — a place name has no coordinates in the hub. */
    static String centreNotTyped(String lang) {
        return pick(lang,
            "I can't measure from there: I know no coordinates for that place. Name a row that has a point, "
                + "or type the coordinates, latitude first: 45.764, 4.8357.",
            "Je ne peux pas mesurer depuis cet endroit : je ne connais pas ses coordonnées. Nommez une ligne qui a "
                + "un point, ou écrivez les coordonnées, latitude d'abord : 45.764, 4.8357.");
    }

    // --- #2096: an underspecified question — what was understood, what is missing, what to ask instead ---------------

    static String clarifyRadius(String lang, String around, List<String> suggestions) {
        return pick(lang,
            "I understood that you are looking for what lies " + around + ". A radius is missing, and I know no "
                + "coordinates for a place name.",
            "J'ai compris que vous cherchez ce qui se trouve " + around + ". Il manque un rayon, et je ne connais pas "
                + "de coordonnées pour un nom de lieu.") + offer(lang, suggestions, "");
    }

    static String byCity(String lang, String prefix, String column, String place) {
        return pick(lang, prefix + " with " + column + " equal to " + place + "?",
            prefix + " avec " + column + " égale à " + place + " ?");
    }

    static String byDistance(String lang, String prefix) {
        return pick(lang, prefix + " within [radius] km of [latitude], [longitude]?",
            prefix + " à moins de [rayon] km de [latitude], [longitude] ?");
    }

    static String clarifyMetric(String lang, String word, String stem, List<String> figures) {
        return pick(lang,
            "I understood that you want a ranking (“" + word + "”). The metric that ranks it is missing: I do not "
                + "choose it for you.",
            "J'ai compris que vous voulez un classement (« " + word + " »). Il manque l'indicateur qui le classe : "
                + "je ne le choisis pas à votre place.")
            + offer(lang, List.of(pick(lang, stem + ", by [metric]?", stem + ", par [indicateur] ?")),
                labelled(lang, "declared figures", "indicateurs déclarés", figures));
    }

    static String clarifyPeriod(String lang, String word, String stem, List<String> dates) {
        return pick(lang,
            "I understood that you are looking for “" + word + "” rows. The period is missing: this scope does not "
                + "declare what “" + word + "” means.",
            "J'ai compris que vous cherchez des lignes « " + word + " ». Il manque la période : ce périmètre ne "
                + "déclare pas ce que « " + word + " » veut dire.")
            + offer(lang, List.of(pick(lang, stem + ", since [YYYY-MM-DD]?", stem + ", depuis le [AAAA-MM-JJ] ?")),
                labelled(lang, "declared dates", "dates déclarées", dates));
    }

    static String clarifyThreshold(String lang, String word, String stem, boolean below, Optional<String> named,
                                   List<String> figures) {
        String en = below ? "below" : "above";
        String fr = below ? "en dessous de" : "au-dessus de";
        return pick(lang,
            "I understood that you filter on “" + word + "”. The threshold is missing: this scope does not declare "
                + "what “" + word + "” means.",
            "J'ai compris que vous filtrez sur « " + word + " ». Il manque le seuil : ce périmètre ne déclare pas "
                + "ce que « " + word + " » veut dire.")
            + offer(lang, List.of(pick(lang, stem + ", with " + named.orElse("[column]") + " " + en + " [threshold]?",
                    stem + ", avec " + named.orElse("[colonne]") + " " + fr + " [seuil] ?")),
                named.isPresent() ? "" : labelled(lang, "declared figures", "indicateurs déclarés", figures));
    }

    /** " You can ask “a” or “b” (declared …)." — nothing when there is nothing grounded to offer. */
    private static String offer(String lang, List<String> suggestions, String labelled) {
        if (suggestions.isEmpty()) return "";
        String joined = suggestions.stream().map(s -> pick(lang, "“" + s + "”", "« " + s + " »"))
            .collect(Collectors.joining(pick(lang, " or ", " ou ")));
        return pick(lang, " You can ask ", " Vous pouvez demander ") + joined
            + (labelled.isEmpty() ? "" : " (" + labelled + ")") + ".";
    }

    private static String labelled(String lang, String en, String fr, List<String> names) {
        return names.isEmpty() ? "" : pick(lang, en, fr) + pick(lang, ": ", " : ") + String.join(", ", names);
    }

    static String undocumentedColumn(String lang, String column, List<String> declaredColumns) {
        String known = listed(lang, declaredColumns);
        return pick(lang,
            "I won't run this: '" + column + "' is not a declared column of this scope (known: " + known
                + "). If it should exist, add it to the entity manifest.",
            "Je n'exécuterai pas cette requête : « " + column + " » n'est pas une colonne déclarée de ce périmètre "
                + "(connues : " + known + "). Si elle devrait exister, ajoutez-la au manifeste de l'entité.");
    }

    /**
     * #2156: a materialised metric read with no current generation for the tenant. {@code since}: when its build was
     * asked for, null when none is pending yet (never invented).
     */
    static String metricComputing(String lang, String title, Instant since) {
        String at = since == null ? null : since.toString();
        return pick(lang,
            "The metric '" + title + "' is being computed" + (at == null ? "" : " since " + at)
                + "; ask again in a moment.",
            "L'indicateur « " + title + " » est en cours de calcul" + (at == null ? "" : " depuis " + at)
                + " ; reposez la question dans un instant.");
    }

    /** #2150: a count of a metric that is one row — see {@link ReaggregationGuard}. */
    static String metricAlreadyAggregated(String lang, String title, List<String> measures) {
        String asked = listed(lang, measures);
        return pick(lang,
            "I won't run this: '" + title + "' is a declared metric that already holds its figures in one row: "
                + "counting that row does not count the records. Ask for its value instead: " + asked + ".",
            "Je n'exécuterai pas cette requête : « " + title + " » est un indicateur déclaré qui porte déjà ses chiffres "
                + "sur une seule ligne : compter cette ligne ne compte pas les enregistrements. Demandez plutôt sa valeur : "
                + asked + ".");
    }

    /** #2186: a per-group sum compared for a question that may compare the rows it adds up. */
    static String totalForRows(String lang, String metric, String measure, String column, String rows) {
        return pick(lang,
            "I won't run this: it compares '" + measure + "' of '" + metric + "', the sum of " + column
                + " per group, and I cannot tell whether the question is about each row of " + rows
                + " or about that total. For each row, ask about its " + column + "; for the total, add \"in total\".",
            "Je n'exécuterai pas cette requête : elle compare « " + measure + " » de « " + metric + " », la somme de "
                + column + " par groupe, et je ne sais pas si la question porte sur chaque ligne de " + rows
                + " ou sur ce total. Pour chaque ligne, demandez son " + column + " ; pour le total, ajoutez « au total ».");
    }

    /** #2509: a column the query converts from the unit its card shows, with a factor of the model's own. */
    static String unitConverted(String lang, String column, String unit) {
        return pick(lang,
            "I won't run this: '" + column + "' is in " + unit + ", and the query converts it with a factor it wrote. "
                + "lumnik converts no unit in the chat: ask in " + unit + ".",
            "Je n'exécuterai pas cette requête : « " + column + " » est en " + unit + ", et elle le convertit avec un "
                + "facteur qu'elle a écrit. lumnik ne convertit aucune unité dans le chat : posez la question en " + unit
                + ".");
    }

    /** #2288: a column joined from a metric, added or averaged over rows that are not its groups. */
    static String joinedSum(String lang, String column, String metric, List<String> columns) {
        String by = String.join(", ", columns);
        return pick(lang,
            "I won't run this: '" + column + "' is the figure of each row's group in '" + metric + "' (by " + by
                + "), the same on each of the group's rows; adding or averaging it over the rows counts each group once "
                + "per row. Ask for it by " + by + ", or read the metric '" + metric + "'.",
            "Je n'exécuterai pas cette requête : « " + column + " » est le chiffre du groupe de chaque ligne dans « " + metric
                + " » (par " + by + "), le même sur chacune de ses lignes ; l'additionner ou en faire la moyenne sur les "
                + "lignes compte chaque groupe autant de fois qu'il a de lignes. Demandez-le par " + by + ", ou lisez la "
                + "métrique « " + metric + " ».");
    }

    /**
     * #2882: a column of {@code one} added or averaged over rows a join to {@code many} may repeat; both empty when the
     * tables of the query could not be read. {@code chosen}: the column chooses a figure written in the query.
     */
    static String multipliedSum(String lang, String column, String one, String many, boolean chosen) {
        if (one.isEmpty() || many.isEmpty()) return pick(lang,
            "I won't run this: it adds or averages '" + column + "' over joined tables, and nothing shows that each row is there only once. "
                + "The total may count some rows several times. Ask for the list of the rows with their '" + column + "'.",
            "Je n'exécuterai pas cette requête : elle additionne « " + column + " », ou en fait la moyenne, sur des tables jointes, et rien ne "
                + "montre que chaque ligne n'y est qu'une fois. Le total risque de compter certaines lignes plusieurs fois. Demandez la "
                + "liste des lignes avec leur « " + column + " ».");
        return pick(lang,
            "I won't run this: it adds or averages " + (chosen ? "a figure chosen by " : "") + "'" + column + "' of '" + one + "', joined to '" + many + "'. Nothing shows that a row of '"
                + one + "' meets only one row of '" + many + "': the total may count some rows several times. Ask for the list of the rows of '"
                + one + "' with their '" + column + "'. To get the total, bring '" + many + "' down to one row per row of '" + one
                + "' first, or declare the key of '" + many + "' that the join uses.",
            "Je n'exécuterai pas cette requête : elle additionne " + (chosen ? "un montant choisi selon " : "") + "« " + column + " » de « " + one + " », ou en fait la moyenne, après une jointure avec « "
                + many + " ». Rien ne montre qu'une ligne de « " + one + " » n'y rencontre qu'une ligne de « " + many
                + " » : le total risque de compter certaines lignes plusieurs fois. Demandez la liste des lignes de « " + one + " » avec leur « "
                + column + " ». Pour avoir le total, ramenez d'abord « " + many + " » à une seule ligne par ligne de « " + one
                + " », ou déclarez la clé de « " + many + " » que la jointure utilise.");
    }

    /**
     * #2300: an Entity's formula, added or averaged over rows — whatever the rows are. {@code metrics}: the titles of the
     * metrics it reads, offered as joinedSum offers its metric; none for a formula over the row alone, which reads none.
     */
    static String composedSum(String lang, String column, List<String> metrics) {
        String read = readTheMetrics(lang, metrics);
        return pick(lang,
            "I won't run this: '" + column + "' is a figure its Entity computes on each row from the columns its formula "
                + "names, such as a rate: it is read per row, never added or averaged over rows. Ask for it per row" + read
                + ".",
            "Je n'exécuterai pas cette requête : « " + column + " » est un chiffre que son entité calcule sur chaque ligne "
                + "à partir des colonnes que nomme sa formule, comme un taux : il se lit ligne par ligne, jamais additionné "
                + "ni moyenné sur les lignes. Demandez-le par ligne" + read + ".");
    }

    /**
     * #2304: a periods entry's formula on its metric's own entry — a growth over its two windows — added or averaged
     * over the groups. {@code metric}: the metric's title.
     */
    static String periodFormulaSum(String lang, String column, String metric) {
        return pick(lang,
            "I won't run this: '" + column + "' is a figure the metric '" + metric + "' computes for each group from its "
                + "two windows, such as a growth: it is read per group, never added or averaged over groups. Ask for it "
                + "per group.",
            "Je n'exécuterai pas cette requête : « " + column + " » est un chiffre que la métrique « " + metric
                + " » calcule pour chaque groupe à partir de ses deux fenêtres, comme une croissance : il se lit groupe "
                + "par groupe, jamais additionné ni moyenné sur les groupes. Demandez-le par groupe.");
    }

    /**
     * #2315: a query that computes again, from its operands, a figure its Entity declares as a formula: the chat reads
     * the declared column.
     */
    static String declaredFormula(String lang, String column) {
        return pick(lang,
            "I won't run this: it works out again '" + column + "' from the columns its formula names. '" + column
                + "' is a figure its Entity declares and computes on each row: read that column instead of building the "
                + "figure from its parts.",
            "Je n'exécuterai pas cette requête : elle recalcule « " + column + " » à partir des colonnes que nomme sa "
                + "formule. « " + column + " » est un chiffre que son entité déclare et calcule sur chaque ligne : lisez "
                + "cette colonne plutôt que de reconstruire le chiffre à partir de ses éléments.");
    }

    /**
     * #2399: a query that counts again the days of a declared duration from its two dates — in the session's zone, by
     * another rule.
     */
    static String declaredDuration(String lang, String column) {
        return pick(lang,
            "I won't run this: it counts again '" + column + "' from the two dates it is declared over. '" + column
                + "' is a duration its Entity declares: the days between those dates, each read in the Entity's zone. "
                + "Read that column instead.",
            "Je n'exécuterai pas cette requête : elle recompte « " + column + " » à partir des deux dates sur lesquelles "
                + "elle est déclarée. « " + column + " » est une durée que son entité déclare : les jours entre ces dates, "
                + "chacune lue dans le fuseau de l'entité. Lisez cette colonne.");
    }

    /** ", or read the metric 'a'", ", ou lisez les métriques « a », « b »": nothing when there is no metric to read. */
    private static String readTheMetrics(String lang, List<String> titles) {
        if (titles.isEmpty()) return "";
        boolean one = titles.size() == 1;
        return pick(lang, ", or read the " + (one ? "metric " : "metrics "),
                ", ou lisez " + (one ? "la métrique " : "les métriques "))
            + titles.stream().map(t -> pick(lang, "'" + t + "'", "« " + t + " »")).collect(Collectors.joining(", "));
    }

    /** #2204: a class's labels are the metric's own, declared in its across, never in an entity manifest. */
    static String outOfDomainLabel(String lang, String column, String value, List<String> allowed) {
        String quoted = value.replace("'", "''");
        String known = String.join(", ", allowed);
        return pick(lang,
            "I won't run this: '" + quoted + "' is not a label of " + column + " (known: " + known
                + "). A metric's labels are declared in its across.",
            "Je n'exécuterai pas cette requête : « " + quoted + " » n'est pas un label de " + column
                + " (connus : " + known + "). Les labels d'une métrique se déclarent dans son across.");
    }

    /** #2883: the question denies, and the query only keeps values of {@code column} the question never named. */
    static String deniedValue(String lang, String column, List<String> kept, List<String> known) {
        String all = String.join(", ", known);
        return pick(lang,
            "I won't run this: the question says what is not, and the query only keeps the rows whose " + column + " is "
                + String.join(" or ", kept) + ". Ask again with the value to leave out (known: " + all + ").",
            "Je n'exécuterai pas cette requête : la question dit ce qui n'est pas, et la requête ne garde que les lignes dont "
                + column + " vaut " + String.join(" ou ", kept) + ". Reposez la question avec la valeur à écarter (connues : "
                + all + ").");
    }

    static String outOfDomainValue(String lang, String column, String value, List<String> allowed) {
        // SQL-style escape the value so a literal containing a quote stays unambiguous.
        String quoted = value.replace("'", "''");
        String known = String.join(", ", allowed);
        return pick(lang,
            "I won't run this: '" + quoted + "' is not a declared value of " + column + " (known: " + known
                + "). If it should exist, add it to the entity manifest.",
            "Je n'exécuterai pas cette requête : « " + quoted + " » n'est pas une valeur déclarée de " + column
                + " (connues : " + known + "). Si elle devrait exister, ajoutez-la au manifeste de l'entité.");
    }

    /**
     * @param values the probe's rows, in order; the listing is DEDUPLICATED, the count is not
     * @param capped the probe hit its row limit, so the count is a floor and is worded as one
     */
    static String ambiguousFilter(String lang, String label, List<String> values, boolean capped) {
        List<String> distinct = new ArrayList<>(new LinkedHashSet<>(values));
        List<String> shown = distinct.size() > AmbiguousFilterGuard.MAX_LISTED
            ? distinct.subList(0, AmbiguousFilterGuard.MAX_LISTED) : distinct;
        int more = distinct.size() - shown.size();
        String list = String.join(", ", shown);
        if (french(lang)) {
            return "Ce filtre correspond à " + (capped ? "au moins " : "") + values.size()
                + " lignes, la question n'a donc pas de réponse unique. Correspondances pour " + label + " : " + list
                + (more > 0 ? ", et " + more + " de plus" : "")
                + ". Reformulez en en désignant une — par exemple en filtrant sur " + label + " plutôt que sur le nom.";
        }
        return "That filter matches " + (capped ? "at least " : "") + values.size()
            + " rows, so the question has no single answer. Matching " + label + ": " + list
            + (more > 0 ? ", and " + more + " more" : "")
            + ". Ask again naming one of them — for example by filtering on " + label + " instead of the name.";
    }

    private static String listed(String lang, List<String> names) {
        if (names.size() <= MAX_SHOWN) return String.join(", ", names);
        return String.join(", ", names.subList(0, MAX_SHOWN))
            + ", … (+" + (names.size() - MAX_SHOWN) + pick(lang, " more)", " de plus)");
    }
}
