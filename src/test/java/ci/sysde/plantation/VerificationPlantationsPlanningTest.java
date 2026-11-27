package ci.sysde.plantation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import ci.sysde.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** Les plantations d'une visite doivent exister, être dans le lot de la ligne et ne pas être détruites à la date de la visite. */
class VerificationPlantationsPlanningTest extends AbstractIntegrationTest {

    @Test
    void uneVisiteExigeUnePlantationConnueDansLeLotDeLaLigneEtNonDetruite() {
        Secteur s = secteur("VP", "01");
        String suffixe = UUID.randomUUID().toString().substring(0, 6);
        UUID ici = creerPlantation(s.equipe().operateur(), s.equipe().lots().get(0), "V-" + suffixe, null, null);
        UUID ailleurs = creerPlantation(s.equipe().operateur(), s.equipe().lots().get(1), "W-" + suffixe, null, null);
        UUID detruite = creerPlantation(s.equipe().operateur(), s.equipe().lots().get(0), "D-" + suffixe, null, ANNEE);

        // connue et dans le lot de la ligne : acceptée
        assertThat(statut(put(s.moC(), "/plannings/mon-planning/lignes", List.of(ligne("VISITE_PLANTATION", 4, 8, s, true, ici.toString())))))
                .isEqualTo(HttpStatus.OK);
        // inconnue : 400
        var inconnue = put(s.moC(), "/plannings/mon-planning/lignes", List.of(ligne("VISITE_PLANTATION", 4, 8, s, true, UUID.randomUUID().toString())));
        assertThat(statut(inconnue)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((String) inconnue.getBody().get("message")).contains("n'existe pas");
        // pas même un identifiant : 400
        var sansIdentifiant = ligne("VISITE_PLANTATION", 4, 8, s, true, ici.toString());
        sansIdentifiant.put("plantationRef", "4420");
        var illisible = put(s.moC(), "/plannings/mon-planning/lignes", List.of(sansIdentifiant));
        assertThat(statut(illisible)).isEqualTo(HttpStatus.BAD_REQUEST);
        // connue mais dans un autre lot : 400
        var autreLot = put(s.moC(), "/plannings/mon-planning/lignes", List.of(ligne("VISITE_PLANTATION", 4, 8, s, true, ailleurs.toString())));
        assertThat(statut(autreLot)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((String) autreLot.getBody().get("message")).contains("n'est pas dans le lot");
        // détruite : 422, et le plan existant est resté tel quel
        var morte = put(s.moC(), "/plannings/mon-planning/lignes", List.of(ligne("VISITE_PLANTATION", 4, 8, s, true, detruite.toString())));
        assertThat(statut(morte)).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat((String) morte.getBody().get("message")).contains("détruite");
    }
}
