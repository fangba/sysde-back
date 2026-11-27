package ci.sysde.plantation;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import ci.sysde.common.BusinessException;
import ci.sysde.iam.compte.CsvLecture;
import ci.sysde.plantation.PlantationDtos.ImportRejection;
import ci.sysde.plantation.PlantationDtos.ImportReport;
import ci.sysde.plantation.PlantationsEcriture.Contexte;
import ci.sysde.plantation.PlantationsEcriture.Entree;
import ci.sysde.plantation.Territoire.LotInfo;
import ci.sysde.security.Acteur;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Import de plantations par fichier : GeoJSON (FeatureCollection : propriétés et contour) ou CSV (colonne {@code geom} en WKT).
 * Les colonnes sont celles de la table : {@code nom_plantation}, {@code num_nat_plantation}, {@code code_plantation},
 * {@code ref_lot} (numéro du lot, 1 à 55), {@code ref_operateur} (facultatif), {@code num_nat_planteur}, {@code code_planteur},
 * {@code nom_planteur}, {@code contact_planteur}, {@code num_piece_planteur}, {@code type_piece_planteur}, {@code code_geo},
 * {@code superficie_declaree_ha}, {@code village}, {@code clone}, {@code annee_planting}, {@code annee_saignee},
 * {@code annee_destruction}.
 *
 * <p>Une plantation déjà connue (même numéro national, à défaut même code chez l'opérateur du lot) est mise à jour, les autres
 * sont créées. Chaque ligne passe par les mêmes règles qu'une saisie à l'écran ; une ligne refusée n'empêche pas les autres.
 * En simulation, tout est joué puis annulé : le rapport est celui d'un vrai import.
 */
@Service
class ImportPlantations {

    static final int LIGNES_MAX = 5_000;

    /** Une ligne du fichier : son numéro, ses valeurs par colonne et son contour GeoJSON (fichier GeoJSON seulement). */
    private record LigneFichier(int numero, Map<String, String> valeurs, String geoJson) {
    }

    private final PlantationsEcriture ecriture;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    ImportPlantations(PlantationsEcriture ecriture, JdbcClient jdbc, ObjectMapper json) {
        this.ecriture = ecriture;
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional
    ImportReport importer(Acteur acteur, String nomFichier, byte[] contenu, boolean simulation) {
        List<LigneFichier> lignes = lire(nomFichier, contenu);
        if (lignes.isEmpty()) {
            throw invalide("Le fichier ne contient aucune plantation.");
        }
        if (lignes.size() > LIGNES_MAX) {
            throw invalide("Le fichier compte plus de " + LIGNES_MAX + " lignes : découpez-le.");
        }
        Contexte contexte = ecriture.contexte(acteur);
        int crees = 0;
        int misesAJour = 0;
        List<ImportRejection> rejets = new ArrayList<>();
        Map<String, Map<String, List<Integer>>> contactsParPlanteur = new LinkedHashMap<>();
        for (LigneFichier l : lignes) {
            // Un point de sauvegarde par ligne : une ligne refusée par la base n'abîme pas la transaction des autres.
            jdbc.sql("savepoint import_ligne").update();
            try {
                boolean creee = appliquer(contexte, l);
                jdbc.sql("release savepoint import_ligne").update();
                if (creee) {
                    crees++;
                } else {
                    misesAJour++;
                }
                String planteur = net(l.valeurs().get("num_nat_planteur"));
                String contact = net(l.valeurs().get("contact_planteur"));
                if (planteur != null && contact != null) {
                    contactsParPlanteur.computeIfAbsent(planteur, k -> new LinkedHashMap<>())
                            .computeIfAbsent(contact, k -> new ArrayList<>()).add(l.numero());
                }
            } catch (BusinessException | IllegalArgumentException | DataAccessException e) {
                jdbc.sql("rollback to savepoint import_ligne").update();
                rejets.add(new ImportRejection(l.numero(), e instanceof DataAccessException d ? motifBase(d) : e.getMessage()));
            }
        }
        if (simulation) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        }
        return new ImportReport(simulation, lignes.size(), crees, misesAJour, rejets.size(), List.copyOf(rejets),
                avertissements(contactsParPlanteur));
    }

    /** Vrai si la plantation a été créée, faux si elle a été mise à jour. */
    private boolean appliquer(Contexte c, LigneFichier l) {
        Map<String, String> v = l.valeurs();
        int numeroLot = entier(v, "ref_lot", true);
        LotInfo lot = c.lots().values().stream().filter(x -> x.numero() == numeroLot).findFirst()
                .orElseThrow(() -> invalide("Lot " + numeroLot + " hors de votre périmètre."));
        String operateur = net(v.get("ref_operateur"));
        if (operateur != null && lot.operateur() != null && !operateur.equalsIgnoreCase(lot.operateur())) {
            throw invalide("Le lot " + numeroLot + " est confié à " + lot.operateur() + ", pas à " + operateur + ".");
        }
        String typePiece = typePiece(net(v.get("type_piece_planteur")));
        String wkt = net(v.get("geom"));
        Entree e = new Entree(net(v.get("nom_plantation")), net(v.get("num_nat_plantation")), net(v.get("code_plantation")), lot.id(),
                net(v.get("num_nat_planteur")), net(v.get("code_planteur")), net(v.get("nom_planteur")), net(v.get("contact_planteur")),
                net(v.get("num_piece_planteur")), typePiece, net(v.get("code_geo")), l.geoJson(), l.geoJson() == null ? wkt : null,
                decimal(v, "superficie_declaree_ha"), net(v.get("village")), net(v.get("clone")), entier(v, "annee_planting", false),
                entier(v, "annee_saignee", false), entier(v, "annee_destruction", false));
        UUID existante = trouver(lot, e);
        if (existante == null) {
            ecriture.creerDans(c, e);
            return true;
        }
        ecriture.modifierDans(c, existante, e, null);
        return false;
    }

    /** La plantation déjà connue : même numéro national, à défaut même code chez l'opérateur du lot. */
    private UUID trouver(LotInfo lot, Entree e) {
        if (e.numNat() != null) {
            UUID id = jdbc.sql("select id_plantation from plantation.plantation where num_nat_plantation = :n and supprime_le is null")
                    .param("n", e.numNat()).query(UUID.class).optional().orElse(null);
            if (id != null) {
                return id;
            }
        }
        if (e.code() != null) {
            return jdbc.sql("select id_plantation from plantation.plantation where operateur_id = :o and code_plantation = :c and supprime_le is null")
                    .param("o", lot.operateurId()).param("c", e.code()).query(UUID.class).optional().orElse(null);
        }
        return null;
    }

    // ------------------------------------------------------------------ lecture du fichier

    private List<LigneFichier> lire(String nomFichier, byte[] contenu) {
        String nom = nomFichier == null ? "" : nomFichier.toLowerCase(Locale.ROOT);
        String texte = new String(contenu, StandardCharsets.UTF_8);
        try {
            boolean geojson = nom.endsWith(".geojson") || nom.endsWith(".json") || texte.stripLeading().startsWith("{");
            return geojson ? lireGeoJson(texte) : lireCsv(texte);
        } catch (IllegalArgumentException e) {
            throw invalide(e.getMessage());
        }
    }

    private List<LigneFichier> lireCsv(String texte) {
        CsvLecture.Resultat r = CsvLecture.lire(texte);
        if (!r.entetes().contains("nom_plantation") || !r.entetes().contains("ref_lot")) {
            throw new IllegalArgumentException("Colonnes obligatoires absentes : nom_plantation et ref_lot.");
        }
        return r.lignes().stream().map(l -> new LigneFichier(l.numero(), l.valeurs(), null)).toList();
    }

    private List<LigneFichier> lireGeoJson(String texte) {
        JsonNode racine;
        try {
            racine = json.readTree(texte);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Le fichier GeoJSON est illisible.");
        }
        JsonNode features = "Feature".equals(racine.path("type").asString("")) ? json.createArrayNode().add(racine) : racine.path("features");
        if (!features.isArray()) {
            throw new IllegalArgumentException("Un GeoJSON de type FeatureCollection est attendu.");
        }
        List<LigneFichier> lignes = new ArrayList<>();
        int numero = 0;
        for (JsonNode f : features) {
            numero++;
            Map<String, String> valeurs = new LinkedHashMap<>();
            f.path("properties").properties().forEach(e -> {
                if (!e.getValue().isNull() && !e.getValue().isArray() && !e.getValue().isObject()) {
                    valeurs.put(CsvLecture.normaliser(e.getKey()), e.getValue().asString());
                }
            });
            JsonNode g = f.path("geometry");
            lignes.add(new LigneFichier(numero, valeurs, g.isObject() ? g.toString() : null));
        }
        return lignes;
    }

    // ------------------------------------------------------------------ valeurs

    private static String net(String texte) {
        return texte == null || texte.isBlank() ? null : texte.strip();
    }

    private static Integer entier(Map<String, String> v, String colonne, boolean obligatoire) {
        String t = net(v.get(colonne));
        if (t == null) {
            if (obligatoire) {
                throw invalide("La colonne « " + colonne + " » est obligatoire.");
            }
            return null;
        }
        try {
            return new BigDecimal(t.replace(',', '.')).intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw invalide("« " + t + " » n'est pas un nombre entier valide (colonne « " + colonne + " »).");
        }
    }

    private static BigDecimal decimal(Map<String, String> v, String colonne) {
        String t = net(v.get(colonne));
        if (t == null) {
            return null;
        }
        try {
            return new BigDecimal(t.replace(',', '.').replace(" ", ""));
        } catch (NumberFormatException e) {
            throw invalide("« " + t + " » n'est pas un nombre valide (colonne « " + colonne + " »).");
        }
    }

    /** « Carte consulaire », « passeport », « Extrait de naissance »… : rapportés aux valeurs de la base ; le reste est refusé par la saisie. */
    private static String typePiece(String t) {
        if (t == null) {
            return null;
        }
        String s = Normalizer.normalize(t, Normalizer.Form.NFD).replaceAll("\\p{M}", "").strip().toUpperCase(Locale.ROOT)
                .replaceAll("[\\s-]+", "_");
        return switch (s) {
            case "PASSPORT" -> "PASSEPORT";
            case "EXTRAIT_DE_NAISSANCE" -> "EXTRAIT_NAISSANCE";
            default -> s;
        };
    }

    /** Un planteur importé avec deux contacts différents : à lire, rien n'est bloqué. */
    private static List<String> avertissements(Map<String, Map<String, List<Integer>>> contactsParPlanteur) {
        List<String> sortie = new ArrayList<>();
        contactsParPlanteur.forEach((planteur, contacts) -> {
            if (contacts.size() > 1) {
                Set<Integer> lignes = new LinkedHashSet<>();
                contacts.values().forEach(lignes::addAll);
                sortie.add("Le planteur " + planteur + " apparaît avec " + contacts.size() + " contacts différents (lignes "
                        + String.join(", ", lignes.stream().map(String::valueOf).toList()) + ").");
            }
        });
        return sortie;
    }

    /** Le motif d'un refus de la base : un message métier tel quel, une contrainte en français. */
    private static String motifBase(DataAccessException e) {
        Throwable cause = e.getMostSpecificCause();
        String message = cause == null || cause.getMessage() == null ? "" : cause.getMessage();
        String ligne = message.lines().findFirst().orElse("");
        if (ligne.contains("ux_plantation_code_operateur")) {
            return "Ce code existe déjà chez cet opérateur.";
        }
        if (ligne.contains("ux_plantation_num_nat")) {
            return "Ce numéro national est déjà attribué.";
        }
        if (ligne.contains("ux_plantation_code_geo")) {
            return "Ce code de géoréférencement est déjà attribué.";
        }
        if (ligne.contains("violates") || ligne.contains("duplicate key")) {
            return "La ligne viole une règle de la base (valeur déjà prise ou hors limites).";
        }
        return ligne.isBlank() ? "La ligne n'a pas pu être enregistrée." : ligne;
    }

    private static BusinessException invalide(String message) {
        return new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", message);
    }
}
