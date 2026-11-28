package ci.sysde.referentiel;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import ci.sysde.common.BusinessException;
import ci.sysde.referentiel.ReferentielDtos.Operator;
import ci.sysde.stockage.StockageObjets;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Le fichier du logo : contrôlé (vraie image PNG ou JPEG, taille raisonnable) puis rangé à part de la base. */
@Service
class LogoService {

    /** Au-delà, un petit fichier pourrait se déployer en une image énorme en mémoire, chez le serveur comme sur la tablette. */
    private static final int COTE_MAX = 4000;

    record Fichier(String type, byte[] octets) {
    }

    private final JdbcClient jdbc;
    private final StockageObjets stockage;
    private final OperateurService operateurs;

    LogoService(JdbcClient jdbc, StockageObjets stockage, OperateurService operateurs) {
        this.jdbc = jdbc;
        this.stockage = stockage;
        this.operateurs = operateurs;
    }

    @Transactional(readOnly = true)
    long tailleMax() {
        return jdbc.sql("select valeur::bigint from util.parametre where cle = 'logo.taille_max_octets' and supprime_le is null")
                .query(Long.class).optional().orElse(1_048_576L);
    }

    @Transactional
    Operator enregistrer(UUID operateurId, byte[] contenu) {
        operateurs.lire(operateurId);                                  // 404 avant d'écrire quoi que ce soit
        String type = controler(contenu);
        String empreinte = empreinte(contenu);
        String dossier = "logos/" + operateurId;
        String nom = empreinte + ("image/png".equals(type) ? ".png" : ".jpg");
        String cle = dossier + "/" + nom;
        if (!stockage.existe(cle)) {
            stockage.enregistrer(dossier, nom, contenu);
        }
        jdbc.sql("update referentiel.operateur set logo_cle = :cle, logo_type = :type, logo_empreinte = :e where id = :id and supprime_le is null")
                .param("cle", cle).param("type", type).param("e", empreinte).param("id", operateurId).update();
        return operateurs.lire(operateurId);
    }

    @Transactional
    Operator retirer(UUID operateurId) {
        operateurs.lire(operateurId);
        jdbc.sql("update referentiel.operateur set logo_cle = null, logo_type = null, logo_empreinte = null where id = :id and supprime_le is null")
                .param("id", operateurId).update();
        return operateurs.lire(operateurId);
    }

    @Transactional(readOnly = true)
    Fichier contenu(UUID operateurId) {
        record Cle(String type, String cle) {
        }
        Cle c = jdbc.sql("select logo_type, logo_cle from referentiel.operateur where id = :id and supprime_le is null and logo_cle is not null")
                .param("id", operateurId)
                .query((rs, n) -> new Cle(rs.getString("logo_type"), rs.getString("logo_cle"))).optional()
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE", "Cet opérateur n'a pas de logo."));
        return new Fichier(c.type(), stockage.lire(c.cle()));
    }

    /** Le type vient du contenu, jamais de ce que déclare le client ; l'image doit se lire en entier. */
    private static String controler(byte[] contenu) {
        try (ImageInputStream flux = ImageIO.createImageInputStream(new ByteArrayInputStream(contenu))) {
            var lecteurs = ImageIO.getImageReaders(flux);
            if (!lecteurs.hasNext()) {
                throw invalide("Le logo doit être une image PNG ou JPEG.");
            }
            ImageReader lecteur = lecteurs.next();
            try {
                lecteur.setInput(flux);
                String format = lecteur.getFormatName().toLowerCase(java.util.Locale.ROOT);
                if (!format.equals("png") && !format.equals("jpeg")) {
                    throw invalide("Le logo doit être une image PNG ou JPEG.");
                }
                if (lecteur.getWidth(0) > COTE_MAX || lecteur.getHeight(0) > COTE_MAX) {
                    throw invalide("Le logo ne doit pas dépasser " + COTE_MAX + " pixels de côté.");
                }
                lecteur.read(0);
                return "image/" + format;
            } finally {
                lecteur.dispose();
            }
        } catch (IOException | IllegalArgumentException e) {
            throw invalide("Cette image est illisible.");
        }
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
}
