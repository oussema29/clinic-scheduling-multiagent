package clinique.triage;

import clinique.common.Urgence;
import clinique.common.Log;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Triage via l'API distante Gemini. Seule la cle API vient de l'environnement.
 */
public final class TriageLLM {
    private static final String API_URL =
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
    private static final String MODEL = "gemini-3.1-flash-lite";
    private static final int TIMEOUT_MS = 10000;
    private static final String API_KEY_ENV = "CLINIQUE_TRIAGE_API_KEY";

    private TriageLLM() {}

    public static boolean actif() {
        String key = System.getenv(API_KEY_ENV);
        return key != null && !key.isBlank();
    }

    public static Optional<TriageRegles.Resultat> classer(String texte) {
        try {
            String prompt = "Tu es un agent de triage medical. Analyse uniquement le texte du patient. "
                    + "Choisis une specialite parmi exactement: cardiologie, dermatologie, generaliste. "
                    + "Palpitations, tension arterielle elevee ou suivi cardiovasculaire orientent vers cardiologie; "
                    + "toux, fievre ou mal de gorge vers generaliste; eruption ou demangeaisons vers dermatologie. "
                    + "Choisis l'urgence exactement parmi: normale, haute. "
                    + "Choisis haute uniquement si le texte decrit un signe grave actuel, comme douleur thoracique "
                    + "intense, difficulte importante a respirer au repos, perte de connaissance, paralysie ou "
                    + "saignement abondant. Des palpitations seules ou une tension elevee sans signe grave "
                    + "ne suffisent pas: classe-les normale. N'invente pas de symptome ni de mesure. "
                    + "Reponds uniquement avec un objet JSON valide contenant: "
                    + "{\"specialite\":\"...\",\"urgence\":\"...\",\"justification\":\"...\"}. "
                    + "Texte du patient: " + texte;

            String body = "{\"model\":" + quote(MODEL) + ",\"messages\":["
                    + "{\"role\":\"system\",\"content\":\"Retourne uniquement du JSON valide.\"},"
                    + "{\"role\":\"user\",\"content\":" + quote(prompt) + "}],"
                    + "\"temperature\":0}";

            HttpRequest request = HttpRequest.newBuilder(URI.create(API_URL))
                    .timeout(Duration.ofMillis(TIMEOUT_MS))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + System.getenv(API_KEY_ENV))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> response = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(TIMEOUT_MS))
                    .build()
                    .send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                Log.toujours("triage", "API Gemini HTTP " + response.statusCode() + "; repli sur les regles");
                return Optional.empty();
            }

            String resultatJson = extraireContenuOpenAI(response.body());
            if (resultatJson == null) return Optional.empty();

            Matcher objet = Pattern.compile("\\{.*\\}", Pattern.DOTALL).matcher(resultatJson);
            if (objet.find()) resultatJson = objet.group();

            String specialite = extraireValeurTexte(resultatJson, "specialite");
            String urgence = extraireValeurTexte(resultatJson, "urgence");
            String justification = extraireValeurTexte(resultatJson, "justification");
            if (specialite == null || urgence == null) return Optional.empty();

            specialite = normaliserSpecialite(specialite);
            if (!specialite.equals("cardiologie") && !specialite.equals("dermatologie")
                    && !specialite.equals("generaliste")) {
                Log.toujours("triage", "Reponse Gemini avec specialite invalide; repli sur les regles");
                return Optional.empty();
            }

            Urgence niveau = "haute".equals(normaliser(urgence)) ? Urgence.HAUTE : Urgence.NORMALE;
            if (justification == null || justification.isBlank()) justification = "classification par LLM";
            return Optional.of(new TriageRegles.Resultat(specialite, niveau, justification, "llm"));
        } catch (Exception e) {
            Log.toujours("triage", "Appel Gemini echoue (" + e.getClass().getSimpleName()
                    + "); repli sur les regles");
            return Optional.empty();
        }
    }

    private static String extraireContenuOpenAI(String json) {
        Matcher m = Pattern.compile("\"content\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .matcher(json);
        if (!m.find()) return null;
        return decoderChaine(m.group(1));
    }

    private static String extraireValeurTexte(String json, String cle) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(cle) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .matcher(json);
        return m.find() ? decoderChaine(m.group(1)) : null;
    }

    private static String normaliserSpecialite(String s) {
        return normaliser(s).replace(" ", "");
    }

    private static String normaliser(String s) {
        return java.text.Normalizer.normalize(s == null ? "" : s, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT)
                .trim();
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\"";
    }

    private static String decoderChaine(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                out.append(c);
                continue;
            }
            char e = s.charAt(++i);
            switch (e) {
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'b': out.append('\b'); break;
                case 'f': out.append('\f'); break;
                case '"': case '\\': case '/': out.append(e); break;
                case 'u':
                    if (i + 4 < s.length()) {
                        try {
                            out.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                            i += 4;
                        } catch (NumberFormatException ex) { out.append("\\u"); }
                    }
                    break;
                default: out.append(e);
            }
        }
        return out.toString();
    }
}
