package ci.sysde.realisation;

import java.io.IOException;
import java.util.UUID;

import ci.sysde.common.BusinessException;
import ci.sysde.realisation.RapportDtos.Report;
import ci.sysde.realisation.RapportDtos.ReportInput;
import ci.sysde.security.Acteur;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Rapports de visite de plantation. Envoi : {@code REALISER_ACTIVITE} ; lecture : {@code CONSULTER_ACTIVITE}. */
@RestController
class RapportController {

    private final RapportService rapports;

    RapportController(RapportService rapports) {
        this.rapports = rapports;
    }

    /** Les données saisies d'une version. Toujours 200 : le rejeu est sans effet. */
    @PutMapping("/realisations/{id}/rapport/{version}")
    @PreAuthorize("hasAuthority('PERM_REALISER_ACTIVITE')")
    Report envoyer(@PathVariable UUID id, @PathVariable int version, @Valid @RequestBody ReportInput in, Authentication auth) {
        return rapports.recevoir(Acteur.depuis(auth), id, version, in);
    }

    /** Le PDF d'une version déjà annoncée : le corps est le fichier lui-même. La taille est contrôlée avant de tout lire. */
    @PutMapping(value = "/realisations/{id}/rapport/{version}/pdf", consumes = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("hasAuthority('PERM_REALISER_ACTIVITE')")
    Report envoyerPdf(@PathVariable UUID id, @PathVariable int version, HttpServletRequest requete, Authentication auth)
            throws IOException {
        long max = rapports.tailleMax();
        if (requete.getContentLengthLong() > max) {
            throw trop(max);
        }
        byte[] contenu = requete.getInputStream().readNBytes((int) max + 1);
        if (contenu.length > max) {
            throw trop(max);
        }
        return rapports.recevoirPdf(Acteur.depuis(auth), id, version, contenu);
    }

    @GetMapping("/realisations/{id}/rapport")
    @PreAuthorize("hasAuthority('PERM_CONSULTER_ACTIVITE')")
    Report lire(@PathVariable UUID id, Authentication auth) {
        return rapports.dernier(Acteur.depuis(auth), id);
    }

    @GetMapping("/realisations/{id}/rapport/{version}/pdf")
    @PreAuthorize("hasAuthority('PERM_CONSULTER_ACTIVITE')")
    ResponseEntity<byte[]> telecharger(@PathVariable UUID id, @PathVariable int version, Authentication auth) {
        var f = rapports.pdf(Acteur.depuis(auth), id, version);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
                .cacheControl(CacheControl.noCache().cachePrivate())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename(f.nom()).build().toString())
                .body(f.octets());
    }

    private static BusinessException trop(long max) {
        return new BusinessException(HttpStatus.CONTENT_TOO_LARGE, "RAPPORT_TROP_VOLUMINEUX",
                "Le rapport dépasse " + (max / 1024) + " Kio.");
    }
}
