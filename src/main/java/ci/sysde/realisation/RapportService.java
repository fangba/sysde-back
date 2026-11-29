package ci.sysde.realisation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;

import ci.sysde.common.BusinessException;
import ci.sysde.realisation.RapportDtos.Report;
import ci.sysde.realisation.RapportDtos.ReportInput;
import ci.sysde.realisation.RapportDtos.VisitReport;
import ci.sysde.security.Acteur;
import ci.sysde.stockage.StockageObjets;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Rapports de visite de plantation (endpoints-back.md §3bis). La tablette envoie les données puis le PDF ; les deux envois sont
 * rejouables. Une version écrite ne change plus : une correction est une version supérieure, sous le même numéro.
 *
 * <p>Le serveur ne peut pas vérifier que le PDF dit la même chose que les données : il contrôle le format, la taille, l'auteur
 * et la cohérence des signatures déclarées.
 */
@Service
class RapportService {

    private static final long TAILLE_MAX_PAR_DEFAUT = 2L * 1024 * 1024;

    /** La seule activité qui a ce formulaire. */
    private static final String ACTIVITE = "VISITE_PLANTATION";

    private record Cible(UUID compteId, String statut, String activite, OffsetDateTime debut) {
    }

    private record Version(int version, String numero, String empreinte, String pdfEmpreinte) {
    }

    private final JdbcClient jdbc;
    private final RealisationService realisations;
    private final StockageObjets stockage;
    private final ObjectMapper json;

    RapportService(JdbcClient jdbc, RealisationService realisations, StockageObjets stockage, ObjectMapper json) {
        this.jdbc = jdbc;
        this.realisations = realisations;
        this.stockage = stockage;
        this.json = json;
    }

    @Transactional(readOnly = true)
    long tailleMax() {
        return jdbc.sql("select valeur::bigint from util.parametre where cle = 'rapport.taille_max_octets' and supprime_le is null")
                .query(Long.class).optional().orElse(TAILLE_MAX_PAR_DEFAUT);
    }

    // ------------------------------------------------------------------ réception

    @Transactional
    Report recevoir(Acteur acteur, UUID realisationId, int version, ReportInput in) {
        verifierVersion(version);
        Cible cible = cible(acteur, realisationId);
        if (!ACTIVITE.equals(cible.activite())) {
            throw new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "REGLE_METIER",
                    "Seule une visite de plantation a ce rapport.");
        }
        if (!"TERMINEE".equals(cible.statut())) {
            throw new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "REGLE_METIER",
                    "Le rapport s'envoie une fois la visite terminée.");
        }
        verifierSignatures(in.content());

        String empreinte = empreinte(json.writeValueAsString(in).getBytes(StandardCharsets.UTF_8));
        var existante = version(realisationId, version);
        if (existante != null) {
            if (!existante.empreinte().equals(empreinte)) {
                throw conflit("La version " + version + " de ce rapport existe déjà avec un autre contenu : envoyez une nouvelle version.");
            }
            return fiche(realisationId, version);                         // rejeu : sans effet
        }

        record Dernier(int version, String numero) {
        }
        var dernier = jdbc.sql("select version, numero from planning.rapport_visite where realisation_id = :r order by version desc limit 1")
                .param("r", realisationId).query((rs, n) -> new Dernier(rs.getInt("version"), rs.getString("numero"))).optional()
                .orElse(null);
        if (dernier != null) {
            if (version < dernier.version()) {
                throw conflit("Une version plus récente de ce rapport a déjà été reçue.");
            }
            if (!dernier.numero().equals(in.number())) {
                throw conflit("Une correction garde le numéro du rapport (" + dernier.numero() + ").");
            }
        }
        // Verrou sur le numéro : deux réalisations ne peuvent pas le prendre en même temps.
        jdbc.sql("select pg_advisory_xact_lock(hashtext(:n))").param("n", in.number()).query().singleValue();
        if (jdbc.sql("select exists (select 1 from planning.rapport_visite where numero = :n and realisation_id <> :r)")
                .param("n", in.number()).param("r", realisationId).query(Boolean.class).single()) {
            throw conflit("Le numéro " + in.number() + " est déjà celui d'un autre rapport.");
        }

        jdbc.sql("""
                        insert into planning.rapport_visite (realisation_id, version, numero, modele, modele_version, donnees, empreinte, etabli_le)
                        values (:r, :v, :numero, :modele, :mv, cast(:donnees as jsonb), :empreinte, :etabli)
                        """)
                .param("r", realisationId).param("v", version).param("numero", in.number()).param("modele", in.model())
                .param("mv", in.modelVersion()).param("donnees", json.writeValueAsString(in.content())).param("empreinte", empreinte)
                .param("etabli", in.establishedAt()).update();
        return fiche(realisationId, version);
    }

    @Transactional
    Report recevoirPdf(Acteur acteur, UUID realisationId, int version, byte[] contenu) {
        verifierVersion(version);
        if (!estUnPdf(contenu)) {
            throw invalide("Le fichier n'est pas un PDF.");
        }
        Cible cible = cible(acteur, realisationId);
        var existante = version(realisationId, version);
        if (existante == null) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE",
                    "Rapport introuvable : envoyez ses données avant le PDF.");
        }
        String empreinte = empreinte(contenu);
        if (existante.pdfEmpreinte() != null) {
            if (!existante.pdfEmpreinte().equals(empreinte)) {
                throw conflit("Cette version a déjà un autre PDF : envoyez une nouvelle version.");
            }
            return fiche(realisationId, version);                         // rejeu : sans effet
        }

        // Aucun nom de personne dans le chemin. L'empreinte dans le nom : un envoi interrompu puis repris avec un autre fichier
        // ne se heurte pas au premier (le stockage ne remplace jamais).
        var date = cible.debut().withOffsetSameInstant(ZoneOffset.UTC);
        String dossier = "rapports/%s/%d/%02d/%s".formatted(acteur.operateurId(), date.getYear(), date.getMonthValue(), realisationId);
        String nom = "v" + version + "-" + empreinte.substring(0, 12) + ".pdf";
        String cle = dossier + "/" + nom;
        if (!stockage.existe(cle)) {
            stockage.enregistrer(dossier, nom, contenu);
        }
        jdbc.sql("""
                        update planning.rapport_visite set pdf_cle = :cle, pdf_empreinte = :empreinte, pdf_taille = :taille, pdf_recu_le = now()
                         where realisation_id = :r and version = :v
                        """)
                .param("cle", cle).param("empreinte", empreinte).param("taille", contenu.length)
                .param("r", realisationId).param("v", version).update();
        return fiche(realisationId, version);
    }

    // ------------------------------------------------------------------ lecture

    /** La dernière version. Même visibilité que la réalisation (404 sinon). */
    @Transactional(readOnly = true)
    Report dernier(Acteur acteur, UUID realisationId) {
        realisations.lire(acteur, realisationId);
        Integer version = jdbc.sql("select max(version) from planning.rapport_visite where realisation_id = :r")
                .param("r", realisationId).query(Integer.class).optional().orElse(null);
        if (version == null) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE", "Cette visite n'a pas encore de rapport.");
        }
        return fiche(realisationId, version);
    }

    record Fichier(String nom, byte[] octets) {
    }

    @Transactional(readOnly = true)
    Fichier pdf(Acteur acteur, UUID realisationId, int version) {
        realisations.lire(acteur, realisationId);
        record Cle(String numero, String cle) {
        }
        Cle c = jdbc.sql("select numero, pdf_cle from planning.rapport_visite where realisation_id = :r and version = :v and pdf_cle is not null")
                .param("r", realisationId).param("v", version)
                .query((rs, n) -> new Cle(rs.getString("numero"), rs.getString("pdf_cle"))).optional()
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE", "PDF introuvable."));
        return new Fichier(c.numero() + "-v" + version + ".pdf", stockage.lire(c.cle()));
    }

    // ------------------------------------------------------------------ utilitaires

    /** La réalisation, verrouillée, si elle est bien celle de l'appelant. */
    private Cible cible(Acteur acteur, UUID realisationId) {
        Cible c = jdbc.sql("""
                        select r.compte_id, r.statut, a.code, r.debut_le
                          from planning.realisation r join planning.activite a on a.id = r.activite_id
                         where r.id = :id and r.supprime_le is null for update of r
                        """)
                .param("id", realisationId)
                .query((rs, n) -> new Cible(rs.getObject("compte_id", UUID.class), rs.getString("statut"), rs.getString("code"),
                        rs.getObject("debut_le", OffsetDateTime.class)))
                .optional().orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE",
                        "Réalisation introuvable : envoyez-la avant son rapport."));
        if (!c.compteId().equals(acteur.compteId())) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "ACCES_REFUSE", "Cette réalisation est celle d'un autre compte.");
        }
        return c;
    }

    private Version version(UUID realisationId, int version) {
        return jdbc.sql("select version, numero, empreinte, pdf_empreinte from planning.rapport_visite where realisation_id = :r and version = :v")
                .param("r", realisationId).param("v", version)
                .query((rs, n) -> new Version(rs.getInt("version"), rs.getString("numero"), rs.getString("empreinte").strip(),
                        rs.getString("pdf_empreinte") == null ? null : rs.getString("pdf_empreinte").strip()))
                .optional().orElse(null);
    }

    private Report fiche(UUID realisationId, int version) {
        return jdbc.sql("""
                        select realisation_id, version, numero, modele, modele_version, etabli_le, recu_le, pdf_taille, pdf_recu_le, donnees::text as donnees
                          from planning.rapport_visite where realisation_id = :r and version = :v
                        """)
                .param("r", realisationId).param("v", version)
                .query((rs, n) -> {
                    VisitReport contenu = json.readValue(rs.getString("donnees"), VisitReport.class);
                    Integer taille = rs.getObject("pdf_taille", Integer.class);
                    return new Report(rs.getObject("realisation_id", UUID.class), rs.getInt("version"), rs.getString("numero"),
                            rs.getString("modele"), rs.getInt("modele_version"), rs.getObject("etabli_le", OffsetDateTime.class),
                            rs.getObject("recu_le", OffsetDateTime.class), taille != null, taille,
                            rs.getObject("pdf_recu_le", OffsetDateTime.class), contenu.controller().signed(), contenu);
                })
                .single();
    }

    /** Règles de clôture : le rapporteur signe ; le planteur ou son représentant signe s'il est là ; un visa a un nom. */
    private static void verifierSignatures(VisitReport r) {
        if (!r.reporter().signed()) {
            throw invalide("La signature du rapporteur est obligatoire.");
        }
        boolean quelquUn = r.planter().present() || !vide(r.planter().representativeName());
        if (quelquUn && !r.planter().signed()) {
            throw invalide("Le planteur ou son représentant est présent : sa signature est obligatoire.");
        }
        if (!quelquUn && r.planter().signed()) {
            throw invalide("Signature du planteur sans planteur présent ni représentant nommé.");
        }
        if (r.controller().signed() && vide(r.controller().name())) {
            throw invalide("Le nom du contrôleur est obligatoire avec son visa.");
        }
    }

    private static void verifierVersion(int version) {
        if (version < 1 || version > 999) {
            throw invalide("Version de rapport invalide.");
        }
    }

    static boolean estUnPdf(byte[] c) {
        return c.length > 5 && c[0] == '%' && c[1] == 'P' && c[2] == 'D' && c[3] == 'F' && c[4] == '-';
    }

    private static boolean vide(String t) {
        return t == null || t.isBlank();
    }

    private static String empreinte(byte[] contenu) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(contenu));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static BusinessException invalide(String message) {
        return new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", message);
    }

    private static BusinessException conflit(String message) {
        return new BusinessException(HttpStatus.CONFLICT, "CONFLIT_DONNEES", message);
    }
}
