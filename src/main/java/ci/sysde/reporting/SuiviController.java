package ci.sysde.reporting;

import java.util.List;
import java.util.UUID;

import ci.sysde.reporting.SuiviDtos.AccountTracking;
import ci.sysde.reporting.SuiviDtos.TechnicianTracking;
import ci.sysde.security.Acteur;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Suivi des réalisations, activité par activité (endpoints-back.md §3bis). {@code CONSULTER_ACTIVITE} et non {@code CONSULTER_REPORTING} :
 * chaque technicien consulte les siennes.
 */
@RestController
@PreAuthorize("hasAuthority('PERM_CONSULTER_ACTIVITE')")
class SuiviController {

    private final SuiviService suivi;

    SuiviController(SuiviService suivi) {
        this.suivi = suivi;
    }

    @GetMapping("/realisations/suivi")
    AccountTracking compte(@RequestParam(required = false) Integer annee, @RequestParam(required = false) UUID accountId, Authentication auth) {
        return suivi.compte(Acteur.depuis(auth), accountId, annee);
    }

    @GetMapping("/realisations/suivi/equipe")
    List<TechnicianTracking> equipe(@RequestParam(required = false) Integer annee, Authentication auth) {
        return suivi.equipe(Acteur.depuis(auth), annee);
    }
}
