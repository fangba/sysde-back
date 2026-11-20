package ci.sysde.stockage;

/**
 * Stockage des fichiers (contours importés, photos des réalisations), à part de la base (EXI-08). L'implémentation actuelle écrit sur
 * disque ({@link StockageLocal}) ; un adaptateur MinIO la remplacera sans toucher aux appelants.
 */
public interface StockageObjets {

    /** Enregistre le contenu sous une clé (dossier/nom) et renvoie cette clé. Ne remplace jamais un fichier existant. */
    String enregistrer(String dossier, String nom, byte[] contenu);

    byte[] lire(String cle);

    /** Vrai si un fichier existe sous cette clé : permet de reprendre un enregistrement interrompu sans le refaire. */
    boolean existe(String cle);
}
