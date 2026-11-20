package ci.sysde.realisation;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import ci.sysde.common.BusinessException;
import ci.sysde.realisation.RealisationDtos.Photo;
import ci.sysde.security.Acteur;
import ci.sysde.stockage.StockageObjets;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Photos des réalisations (endpoints-back.md §3bis). Le fichier va dans le stockage d'objets (EXI-08), la base garde sa fiche.
 *
 * <p>Réception : seul le titulaire de la réalisation envoie (y compris un compte désactivé en envoi seul). L'identifiant
 * vient de l'appareil : un renvoi identique est sans effet, un contenu différent sous le même identifiant est un conflit.
 * Le type est reconnu à l'<b>en-tête du fichier</b> (JPEG ou PNG), jamais à ce que déclare le client. Le nombre de photos
 * par réalisation est limité par la base (trigger, paramètre {@code photo.max_par_realisation}).
 */
@Service
class PhotoService {

    private static final long TAILLE_MAX_PAR_DEFAUT = 8L * 1024 * 1024;

    /** Fichier à rendre : type et octets. */
    record Fichier(String type, byte[] octets) {
    }

    private record Existante(UUID realisationId, String empreinte) {
    }

    private static final String COLONNES = """
            select p.id, p.realisation_id, p.type_contenu, p.taille_octets, p.prise_le, p.recue_le
              from planning.photo_realisation p
            """;

    private final JdbcClient jdbc;
    private final RealisationService realisations;
    private final StockageObjets stockage;

    PhotoService(JdbcClient jdbc, RealisationService realisations, StockageObjets stockage) {
        this.jdbc = jdbc;
        this.realisations = realisations;
        this.stockage = stockage;
    }

    /** Taille maximale d'une photo, en octets (paramètre {@code photo.taille_max_octets}). */
    @Transactional(readOnly = true)
    long tailleMax() {
        return jdbc.sql("select valeur::bigint from util.parametre where cle = 'photo.taille_max_octets' and supprime_le is null")
                .query(Long.class).optional().orElse(TAILLE_MAX_PAR_DEFAUT);
    }

    @Transactional
    Photo recevoir(Acteur acteur, UUID realisationId, UUID photoId, byte[] contenu, OffsetDateTime priseLe) {
        if (contenu.length == 0) {
            throw invalide("La photo est vide.");
        }
        String type = type(contenu);

        // Le verrou sur la réalisation fait s'enchaîner deux envois simultanés de la même réalisation.
        UUID titulaire = jdbc.sql("select compte_id from planning.realisation where id = :id and supprime_le is null for update")
                .param("id", realisationId).query(UUID.class).optional()
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE",
                        "Réalisation introuvable : envoyez-la avant ses photos."));
        if (!titulaire.equals(acteur.compteId())) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "ACCES_REFUSE", "Cette réalisation est celle d'un autre compte.");
        }

        String empreinte = empreinte(contenu);
        Existante existante = jdbc.sql("select realisation_id, empreinte from planning.photo_realisation where id = :id")
                .param("id", photoId)
                .query((rs, n) -> new Existante(rs.getObject("realisation_id", UUID.class), rs.getString("empreinte").strip()))
                .optional().orElse(null);
        if (existante != null) {
            if (!existante.realisationId().equals(realisationId)) {
                throw conflit("Cet identifiant de photo est déjà utilisé.");
            }
            if (!existante.empreinte().equals(empreinte)) {
                throw conflit("Cette photo existe déjà avec un autre contenu.");
            }
            return fiche(photoId);                       // rejeu : sans effet
        }

        String dossier = "photos/" + realisationId;
        String nom = photoId + (type.equals("image/png") ? ".png" : ".jpg");
        String cle = dossier + "/" + nom;
        // Un enregistrement interrompu après l'écriture du fichier ne doit pas bloquer le renvoi.
        if (!stockage.existe(cle)) {
            stockage.enregistrer(dossier, nom, contenu);
        }
        jdbc.sql("""
                        insert into planning.photo_realisation (id, realisation_id, type_contenu, taille_octets, empreinte, cle_stockage, prise_le)
                        values (:id, :r, :type, :taille, :empreinte, :cle, :prise)
                        """)
                .param("id", photoId).param("r", realisationId).param("type", type).param("taille", contenu.length)
                .param("empreinte", empreinte).param("cle", cle).param("prise", priseLe).update();
        return fiche(photoId);
    }

    @Transactional(readOnly = true)
    List<Photo> lister(Acteur acteur, UUID realisationId) {
        realisations.lire(acteur, realisationId);          // périmètre : même visibilité que la réalisation (404 sinon)
        return jdbc.sql(COLONNES + " where p.realisation_id = :r order by p.recue_le, p.id").param("r", realisationId)
                .query(PhotoService::photo).list();
    }

    @Transactional(readOnly = true)
    Fichier contenu(Acteur acteur, UUID realisationId, UUID photoId) {
        realisations.lire(acteur, realisationId);
        record Cle(String type, String cle) {
        }
        Cle c = jdbc.sql("select type_contenu, cle_stockage from planning.photo_realisation where id = :id and realisation_id = :r")
                .param("id", photoId).param("r", realisationId)
                .query((rs, n) -> new Cle(rs.getString("type_contenu"), rs.getString("cle_stockage"))).optional()
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE", "Photo introuvable."));
        return new Fichier(c.type(), stockage.lire(c.cle()));
    }

    private Photo fiche(UUID id) {
        return jdbc.sql(COLONNES + " where p.id = :id").param("id", id).query(PhotoService::photo).single();
    }

    private static Photo photo(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Photo(rs.getObject("id", UUID.class), rs.getObject("realisation_id", UUID.class), rs.getString("type_contenu"),
                rs.getInt("taille_octets"), rs.getObject("prise_le", OffsetDateTime.class), rs.getObject("recue_le", OffsetDateTime.class));
    }

    /** JPEG (FF D8 FF) ou PNG (89 50 4E 47 0D 0A 1A 0A), reconnus à l'en-tête. */
    static String type(byte[] c) {
        if (c.length >= 3 && (c[0] & 0xFF) == 0xFF && (c[1] & 0xFF) == 0xD8 && (c[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (c.length >= 8 && (c[0] & 0xFF) == 0x89 && c[1] == 'P' && c[2] == 'N' && c[3] == 'G'
                && c[4] == 0x0D && c[5] == 0x0A && c[6] == 0x1A && c[7] == 0x0A) {
            return "image/png";
        }
        throw invalide("Seules les photos JPEG et PNG sont acceptées.");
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
