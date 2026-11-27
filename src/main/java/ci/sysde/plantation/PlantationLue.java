package ci.sysde.plantation;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Une plantation telle que la vue {@code plantation.v_plantation} la donne : ce qui est saisi, plus ce qui s'en déduit
 * (noms de secteur, lot et section, statut, stade, superficie). Le contact et le numéro de pièce du planteur n'y sont pas.
 * {@code stade} : JEUNE, SAIGNEE ou DETRUITE.
 */
record PlantationLue(UUID id, String numNat, String nom, String code, UUID operateurId, String operateur,
                     String planteurNumNat, String planteurCode, String planteurNom, UUID lotId, int numeroLot,
                     UUID secteurId, String secteurCode, UUID sectionId, String sectionNumero, String sectionNom,
                     String codeGeo, boolean georeferencee, BigDecimal superficieHa, String village, String clonage,
                     Integer anneePlanting, Integer anneeSaignee, Integer anneeDestruction, String stade) {

    static final String DETRUITE = "DETRUITE";
}
