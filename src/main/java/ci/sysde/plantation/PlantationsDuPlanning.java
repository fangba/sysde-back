package ci.sysde.plantation;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import ci.sysde.common.BusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Vérifie les plantations citées par les visites (lignes de planning et activités spontanées) avant l'écriture : la
 * plantation existe, se trouve dans le lot de la ligne et n'est pas détruite à la date de la visite. La base refuse
 * déjà ces cas (clé étrangère, déclencheur) ; ici le message est précis et l'erreur est un 400 ou un 422 lisible.
 */
@Component
public class PlantationsDuPlanning {

    /** Une plantation citée : {@code ref} (identifiant en texte), le lot de la ligne si elle en a un, la date de la visite. */
    public record Citation(String ref, UUID lotId, LocalDate date) {
    }

    private final PlantationRepository plantations;

    PlantationsDuPlanning(PlantationRepository plantations) {
        this.plantations = plantations;
    }

    /** 400 si une plantation est inconnue ou hors du lot indiqué ; 422 si elle est détruite à la date de la visite. */
    public void verifier(List<Citation> citations) {
        Set<String> vues = new HashSet<>();
        for (Citation c : citations) {
            if (!vues.add(c.ref() + "|" + c.lotId() + "|" + c.date())) {
                continue;
            }
            PlantationLue p = identifiant(c.ref()) == null ? null : plantations.trouver(identifiant(c.ref())).orElse(null);
            if (p == null) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE",
                        "La plantation « " + c.ref() + " » n'existe pas.");
            }
            if (c.lotId() != null && !c.lotId().equals(p.lotId())) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE",
                        "La plantation « " + nom(p) + " » n'est pas dans le lot indiqué (lot " + p.numeroLot() + ").");
            }
            if (c.date() != null && p.anneeDestruction() != null && p.anneeDestruction() <= c.date().getYear()) {
                throw new BusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "REGLE_METIER",
                        "La plantation « " + nom(p) + " » est détruite depuis " + p.anneeDestruction() + " : elle ne peut plus être visitée.");
            }
        }
    }

    private static String nom(PlantationLue p) {
        return p.code() != null ? p.code() : p.nom();
    }

    private static UUID identifiant(String ref) {
        try {
            return UUID.fromString(ref.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
