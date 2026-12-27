![](https://dev.lutece.paris.fr/jenkins/buildStatus/icon?job=tech-plugin-liquibase-deploy)
[![Alerte](https://dev.lutece.paris.fr/sonar/api/project_badges/measure?project=fr.paris.lutece.plugins%3Aplugin-liquibase&metric=alert_status)](https://dev.lutece.paris.fr/sonar/dashboard?id=fr.paris.lutece.plugins%3Aplugin-liquibase)
[![Line of code](https://dev.lutece.paris.fr/sonar/api/project_badges/measure?project=fr.paris.lutece.plugins%3Aplugin-liquibase&metric=ncloc)](https://dev.lutece.paris.fr/sonar/dashboard?id=fr.paris.lutece.plugins%3Aplugin-liquibase)
[![Coverage](https://dev.lutece.paris.fr/sonar/api/project_badges/measure?project=fr.paris.lutece.plugins%3Aplugin-liquibase&metric=coverage)](https://dev.lutece.paris.fr/sonar/dashboard?id=fr.paris.lutece.plugins%3Aplugin-liquibase)

# Introduction

This plugin allows for automatic execution of SQL scripts at application startup. Several modes are supported :
 
* Creation : if the database is empty, all create and init scripts will be run.
* Migration : if this plugin was not in use in the previous version, the (previously non empty) database will be configured to use the plugin.
* Update : newly detected scripts will be run.


# Configuration

Par défaut, le plugin ne fait rien. Toutes les configurations sont définies dans le fichier `liquibase-plugin.properties` .

## Propriétés générales

| Propriété| Description| Valeur par défaut|
|-----------------|-----------------|-----------------|
|  `liquibase.enabled.at.startup` | Activer l'exécution du plugin au démarrage de l'application| false|
|  `liquibase.safeRun` | Forcer l'exécution de liquibase sans vérifier si les fichiers existants sont gérés par liquibase (false pour contourner la vérification de sécurité)| true|
|  `liquibase.first.run.request` | Requête SQL facultative pour vérifier s'il s'agit de la première exécution, à la place de la recherche de la table DATABASECHANGELOG dans le schéma de la connexion| |
|  `liquibase.empty.db.request` | Requête SQL facultative pour vérifier si la base de données est vide, à la place de la recherche d'une table dans le schéma de la connexion| |

## Contrôle de version

| Propriété| Description| Valeur par défaut|
|-----------------|-----------------|-----------------|
|  `liquibase.accept.unstable.versions` | Inclure les scripts de mise à jour dont la version cible est égale à la version instable installée (alpha, beta, rc) : liquibase n'exécute alors que les changesets absents de DATABASECHANGELOG. Voir *Scripts de mise à jour d'une version snapshot ou instable*| false|
|  `liquibase.accept.snapshot.versions` | Inclure les scripts de mise à jour dont la version cible est égale à la version snapshot installée : liquibase n'exécute alors que les changesets absents de DATABASECHANGELOG. Voir *Scripts de mise à jour d'une version snapshot ou instable*| false|

## Mode de simulation (Dry Run)

| Propriété| Description| Valeur par défaut|
|-----------------|-----------------|-----------------|
|  `liquibase.dryrun` | Activer le mode de simulation pour générer un script SQL au lieu d'appliquer les modifications à la base de données| false|
|  `liquibase.dryrun.output.file` | Chemin du fichier de sortie pour le script SQL en mode simulation| WEB-INF/plugins/liquibase/liquibase-dryrun.sql|

## Analytique et journalisation

| Propriété| Description| Valeur par défaut|
|-----------------|-----------------|-----------------|
|  `liquibase.analytics.enabled` | Activer l'envoi d'analytiques à Liquibase| false|
|  `liquibase.sql.logLevel` | Définir le niveau de journalisation pour la sortie SQL (OFF, SEVERE, WARNING, INFO, CONFIG, FINE, FINER, FINEST, ALL, DEBUG)| DEBUG|

Le plugin écrit ses étapes au niveau INFO sur le logger `lutece.init` : la base de données au démarrage, puis une ligne à la fin avec la durée, le nombre de changesets exécutés ou enregistrés sans être exécutés, et le nombre de fichiers inclus. La décision prise pour chaque fichier SQL est au niveau DEBUG sur le logger `lutece.init.liquibase` : sur Open Liberty, `lutece.init.liquibase=fine` dans la spécification de trace la fait réapparaître. L'URL de la base n'est pas écrite. Les autres messages du plugin, surtout des erreurs, sont sur le logger de chaque classe, sous `fr.paris.lutece.plugins.liquibase` (ils étaient sur `lutece.application`) : c'est pourquoi le plugin demande lutece-core 8.1.0, dont le `log4j2.xml` déclare `fr.paris.lutece`.

## Mode de migration

| Propriété| Description| Valeur par défaut|
|-----------------|-----------------|-----------------|
|  `liquibase.migration.mode` | Activer le mode de migration pour mettre à jour les versions des plugins et des thèmes dans le datastore sans appliquer les changesets de liquibase| false|
|  `liquibase.accept.myisam.tables` | MySQL / MariaDB : laisser un démarrage de reprise (première exécution de liquibase, mode migration) continuer avec un WARN, au lieu de s'arrêter, quand le schéma contient des tables MyISAM. Ne rend pas la reprise possible, déplace seulement l'échec (voir la mise en garde MyISAM de la reprise)| false|

## Gestion des erreurs

| Propriété| Description| Valeur par défaut|
|-----------------|-----------------|-----------------|
|  `liquibase.failOnError` | Arrêter sur une erreur SQL dans un changeset (true) ou continuer avec les changesets suivants (false)| true|

Avec `liquibase.failOnError=false`, `failOnError:false` est ajouté à la ligne de déclaration de chaque changeset (`-- changeset …`) des fichiers donnés à liquibase, jamais à une autre ligne : liquibase laisse les attributs du changeset hors du checksum, si bien qu'un démarrage avec l'option puis un démarrage normal valident les mêmes checksums.

Un changeset sans aucune instruction (seulement des commentaires ou des directives liquibase) est retiré de son fichier avec un WARN : liquibase le refuse ("'sql' is required") et arrêterait le démarrage, même quand le changeset est seulement marqué comme exécuté. Il n'est jamais enregistré dans `DATABASECHANGELOG` ; une instruction ajoutée plus tard s'exécute une fois.

Une base qui ne contient que les tables de liquibase (`DATABASECHANGELOG`, `DATABASECHANGELOGLOCK`, ou les noms fixés par `liquibase.databaseChangeLogTableName` / `liquibase.databaseChangeLogLockTableName`) est vide : le run crée la table de verrou pour prendre son verrou, et un premier démarrage arrêté avant son premier changeset (arrêt forcé, délai dépassé) est repris depuis le début par le suivant.

## Verrou du changelog

| Propriété| Description| Valeur par défaut|
|-----------------|-----------------|-----------------|
|  `liquibase.changelogLockWaitTimeInMinutes` | Minutes qu'un démarrage attend le verrou du changelog de liquibase avant d'échouer, quand rien ne dit que son détenteur est vivant (réglage liquibase `changelogLockWaitTimeInMinutes`).| 5 (défaut de liquibase)|
|  `liquibase.changelogLock.sessionLock.enabled` | `true` : un démarrage reprend le verrou d'un run dont la session de base de données est terminée (MySQL, MariaDB, PostgreSQL). `false` : seule la ligne de la table de verrou est utilisée.| true|

Un run prend la ligne de verrou de `DATABASECHANGELOGLOCK` (ou de la table nommée par `liquibase.databaseChangeLogLockTableName`) une seule fois, avant de lire quoi que ce soit de la base, et la garde pendant toute la séquence : l'état de la base (base vide, première exécution de liquibase, contrôle MyISAM), les scripts de pré-exécution, la mise à jour principale, le changelog sync des scripts de mise à jour, la mise à jour du datastore (versions des composants) et, sur PostgreSQL, le recalage des séquences ; il la libère à la fin du run, qu'il ait réussi ou échoué (LUT-36317). Des instances démarrées ensemble sur la même base (plusieurs réplicas, mise à jour progressive) passent donc l'une après l'autre : la première migre, les suivantes attendent le verrou, puis trouvent la base à jour et ne rejouent rien. Avant LUT-36317, le verrou était pris par chaque mise à jour de liquibase, après que liquibase avait analysé le changelog, et cette analyse crée `DATABASECHANGELOG` quand elle manque : sur une base vide, le second réplica démarré dans la même seconde échouait sur `Table 'DATABASECHANGELOG' already exists` (MariaDB, `relation "databasechangelog" already exists` sur PostgreSQL) et restait en 503. La table de verrou elle-même peut être créée par deux instances à la fois : le run réessaie, et insère la ligne de verrou sans supprimer la ligne qu'une autre instance vient peut-être de verrouiller. Le mode simulation (`liquibase.dryrun=true`) ne prend pas de verrou, il n'écrit rien en base ; les instructions de verrou de liquibase vont dans sa sortie comme avant. Un démarrage de reprise arrêté sur des tables MyISAM s'arrête avant de prendre le verrou, la table de verrou n'est pas créée.

Le verrou est tenu plus longtemps qu'avant, pendant tout le run. Un run tué en cours (SIGKILL d'un pod, sonde de démarrage qui abandonne, serveur arrêté brutalement) laisse la ligne verrouillée, `lockedby` nommant l'hôte et l'adresse de l'instance tuée. Sauf si le démarrage suivant peut le reprendre (ci-dessous), chaque démarrage suivant attend alors le verrou, échoue avec `Could not acquire change log lock` (service critique de démarrage en échec, HTTP 503), et ce à chaque démarrage tant que le verrou n'est pas libéré à la main.

Arrêt du serveur (SIGTERM d'un pod) : le run se termine après le changeset en cours, rend le verrou, et le démarrage suivant continue avec les changesets restants, y compris ceux d'une première installation interrompue. Open Liberty ferme les connexions environ 30 secondes après le signal : un changeset plus long est coupé en cours, et c'est le cas suivant qui s'applique. Sous Kubernetes, `terminationGracePeriodSeconds`, moins le délai du `preStop`, doit laisser ces 30 secondes.

Run tué (SIGKILL, mémoire épuisée, serveur arrêté pendant un long changeset) : la ligne reste verrouillée, mais le run tenait aussi un verrou de sa session de base de données (`GET_LOCK` sous MySQL / MariaDB, verrou consultatif sous PostgreSQL), sur la connexion qui exécute les changesets, et la base le rend quand cette connexion meurt. Le démarrage suivant obtient ce verrou de session, reprend la ligne et le dit dans un WARN. Une instance qui migre encore garde son verrou, même lente. `lockedby` contient, après l'hôte, ce qu'il faut pour cela : `[db=<serveur de base>;session=<session>;changeset=<condensat du changeset en cours>]`.

Le verrou n'est pas repris, et doit être libéré à la main, quand la ligne a été laissée par une version antérieure du plugin ou par un autre outil, quand le serveur de base n'est plus le même (autre nœud d'un cluster Galera, bascule, pod de base avec un nouveau nom ou une nouvelle adresse), derrière un gestionnaire de connexions en mode transaction (pgbouncer), sous HSQLDB, ou quand `liquibase.changelogLock.sessionLock.enabled` vaut `false`. Quand le nœud entier de l'instance est perdu, la base peut garder sa session longtemps : le WARN donne l'instruction qui la termine (`KILL`, `pg_terminate_backend`). Après un changement de serveur de base, le WARN et l'ERROR nomment les deux serveurs. Le démarrage ne reprend pas le verrou de lui-même : que son serveur accepte les écritures ne prouve pas que l'ancien traitement est mort, plusieurs nœuds d'un cluster Galera les acceptent à la fois.

Quand le run repris était au milieu d'un changeset, un WARN le nomme au moment où il est rejoué. S'il échoue (MySQL / MariaDB, dont le DDL n'est pas transactionnel), une ERROR le dit : sur une première installation, vider le schéma et redémarrer ; sinon compléter ou défaire le changeset à la main. Quand ce changeset était validé dans la base mais pas encore enregistré dans `DATABASECHANGELOG` (liquibase le fait dans une seconde transaction), la ligne le dit : il n'est pas rejoué, un WARN le nomme et il est enregistré en `MARK_RAN`.

Quand un démarrage doit attendre le verrou, un WARN sur le logger `lutece.init` nomme le détenteur, depuis quand et depuis combien de temps (`LiquibaseRunner : waiting for the changelog lock held by <lockedby> since <lockgranted> (<age>)`), au début de l'attente, avec l'instruction qui libère le verrou, puis toutes les minutes. Quand la session du détenteur est vivante, le WARN dit que la migration est en cours et ne donne pas l'instruction de libération. Quand l'attente abandonne, une ERROR sur le même logger reprend le détenteur et donne l'instruction qui libère le verrou pour la base de la connexion, avec le nom de table configuré ; le démarrage échoue ensuite comme avant. Tant que la session du détenteur est vivante, le démarrage n'abandonne pas : il attend la fin de la migration, quelle que soit sa durée, et l'ERROR n'apparaît pas.

Libération manuelle. Vérifier d'abord qu'aucune autre instance ne migre cette base (autre réplica, mise à jour progressive, job sur la même base) : un verrou pris il y a quelques minutes par une instance toujours en marche est une migration en cours, pas un reste, et ne doit pas être libéré. Un pod que Kubernetes ne liste plus (suppression forcée) peut encore tourner et migrer un moment : vérifier dans la base que l'instance n'a plus de session (`SHOW PROCESSLIST` sous MySQL / MariaDB, `pg_stat_activity` sous PostgreSQL). Puis le libérer avec l'instruction que l'ERROR imprime seule sur sa dernière ligne, terminée par un point-virgule, avec le nom de table et le schéma du site, à copier telle quelle (psql -c, client mariadb). Sans l'ERROR, PostgreSQL et HSQLDB :

```sql
UPDATE databasechangeloglock SET locked = false, lockgranted = NULL, lockedby = NULL WHERE id = 1;
```

MySQL / MariaDB :

```sql
UPDATE DATABASECHANGELOGLOCK SET locked = 0, lockgranted = NULL, lockedby = NULL WHERE id = 1;
```

Vérifier que le verrou est libre, puis redémarrer :

```sql
SELECT locked, lockgranted, lockedby FROM databasechangeloglock; -- DATABASECHANGELOGLOCK sous MySQL / MariaDB
```

Ce que devient le changeset que le run tué n'avait pas terminé est décrit plus bas, cas par cas.

Délais : cette attente ne limite qu'un démarrage qui ne peut pas savoir si le détenteur est vivant (ligne sans marque de session, verrou de session désactivé, autre base). Elle doit rester inférieure au délai accordé par la sonde de démarrage (pour Kubernetes `failureThreshold` x `periodSeconds`), pour que l'ERROR soit écrite avant que la sonde ne tue le pod, et le délai de la sonde doit rester supérieur à la plus longue migration attendue (première installation, grosse montée de version), pour qu'un second réplica démarré pendant une migration l'attende au lieu d'échouer, et que la sonde ne tue pas l'instance qui migre. L'attente par défaut est celle de liquibase, 5 minutes : l'augmenter avec `liquibase.changelogLockWaitTimeInMinutes` quand une migration peut durer plus longtemps, ne jamais la descendre sous la plus longue migration.

Ne jamais interrompre un run en cours : c'est ce qui laisse le verrou pris et un changeset appliqué en partie. Le cœur n'interrompt pas non plus le LiquibaseRunner sur un démarrage lent (LUT-36272).

Déploiement : installer une nouvelle base (premier démarrage sur une base vide) avec un seul réplica, ou avec un job qui lance la migration avant le démarrage des réplicas ; augmenter le nombre de réplicas une fois le démarrage terminé. Plusieurs réplicas démarrés ensemble sur une base vide ne cassent rien (ils attendent le verrou), mais chacun attend toute l'installation, qui doit alors tenir dans la sonde de démarrage de chaque réplica.


## Migration interrompue : tous les cas et ce que fait le plugin

Liquibase exécute un changeset, le valide, puis l'enregistre dans `DATABASECHANGELOG` dans une seconde transaction. PostgreSQL annule tout le changeset quand il est coupé avant la validation. MySQL et MariaDB annulent les données (`INSERT`, `UPDATE`, `DELETE` sur des tables InnoDB) mais valident aussitôt chaque `CREATE`, `ALTER`, `DROP`, `RENAME` et `TRUNCATE`, avec ce qui le précède dans le changeset : ce qui est fait reste. Les tableaux ci-dessous donnent, pour chaque cas, ce que fait le démarrage suivant et ce qui reste à faire à la main.

### Qui a le verrou

| Cas | Ce que fait le plugin | À la main |
|---|---|---|
| Plusieurs instances démarrent ensemble | La première migre, les autres attendent, puis trouvent la base à jour. | Rien |
| La migration dure plus que `liquibase.changelogLockWaitTimeInMinutes` | Les autres continuent d'attendre tant que la session de base du détenteur est vivante. | Rien ; la sonde de démarrage doit laisser ce temps |
| Serveur arrêté normalement (SIGTERM, pod supprimé) | Le run se termine après le changeset en cours et rend le verrou. | Rien |
| Pod supprimé de force, mais dont le serveur tourne encore | Sa session de base est vivante : les autres attendent. | Ne pas libérer le verrou : vérifier d'abord les sessions de la base |
| Serveur tué (SIGKILL, mémoire épuisée), connexion coupée | La base termine la session ; le démarrage suivant reprend le verrou (WARN) et continue, voir le tableau suivant. | Rien pour le verrou |
| Réseau muet, ou nœud perdu | La base garde la session jusqu'à son propre délai : les autres attendent. Le WARN donne l'instruction qui termine la session. | Terminer la session si l'instance est morte à coup sûr |
| Verrou laissé par une version antérieure du plugin ou par un autre outil, serveur de base changé, gestionnaire de connexions en mode transaction, HSQLDB, verrou de session désactivé | Rien ne dit si le détenteur est vivant : le démarrage attend, puis échoue, avec l'instruction de libération dans l'ERROR. | Vérifier qu'aucune instance ne migre, puis libérer le verrou |

### Bascule de la base pendant l'installation

Le serveur primaire de la base est perdu pendant la création des tables du core, et un autre serveur prend le relais. Ce qu'on observe :

1. Le changeset en cours échoue (`Socket error`, `MigrationFailedException`), le site répond 503 et la ligne de verrou reste prise, `lockedby` nommant l'ancien serveur.
2. Un WARN peut dire `the changelog lock could not be given back at the end of the run, its database session has ended : the next run takes it over`. C'est vrai quand le démarrage suivant utilise le même serveur de base ; après une bascule, non : le verrou est à libérer à la main.

Ce qu'il faut faire :

1. Vérifier que le nouveau primaire accepte les écritures, et qu'aucune instance ne migre encore.
2. Libérer le verrou avec l'instruction de « Libération manuelle » ci-dessus, sur le nouveau primaire.
3. Redémarrer le site (sous Kubernetes, supprimer le pod). Ne pas vider le schéma : quand aucune table ne contient de ligne, l'installation recommence depuis le début ; sinon, voir le tableau suivant.
4. Vérifier que le verrou est libre et que le site répond.

Essayé sous Kubernetes avec une MariaDB répliquée, primaire coupé quand 3 tables existaient : après la libération, l'installation s'est terminée (352 tables, 894 changesets) sans vider le schéma. Elle a duré 771 secondes sur une machine de test, et la sonde de démarrage, réglée à 600 secondes, a redémarré le conteneur une fois : la sonde doit laisser plus que la plus longue installation.

### Ce que devient le changeset en cours

| Où le run s'est arrêté | PostgreSQL | MySQL / MariaDB | À la main |
|---|---|---|---|
| Entre deux changesets | Le démarrage suivant continue. | Le démarrage suivant continue. | Rien |
| Dans un changeset qui ne modifie que des données | Annulé, rejoué. | Annulé (InnoDB), rejoué. Avec une précondition et plusieurs instructions, le démarrage s'arrête quand même (dernier cas) : le plugin n'analyse pas le SQL. | Rien, ou voir le dernier cas |
| Après la validation des changements, avant l'enregistrement dans `DATABASECHANGELOG` | La ligne de verrou dit qu'il est fait : enregistré en `MARK_RAN`, pas rejoué (WARN). | Pareil. | Rien |
| Pareil, mais le contenu du changeset a changé depuis (autre image) | Il n'est pas pris pour celui qui a été appliqué : il est rejoué. | Pareil. | S'il échoue, le compléter ou le défaire |
| Dans un changeset sans précondition qui crée ou modifie des tables | Annulé, rejoué. | Rejoué depuis sa première instruction (WARN). `DROP TABLE IF EXISTS` suivi de `CREATE TABLE` se répare seul ; un `ALTER` déjà appliqué échoue (ERROR). Le script de création du core est dans ce cas, mais il n'est pas enregistré : le démarrage suivant prendrait la base pour une base v7 et ne créerait jamais les tables manquantes. Quand aucune table ne contient de ligne, il recommence l'installation depuis le début (WARN). Une seule ligne suffit pour garder les tables, car le script commence par les supprimer. | Seulement s'il échoue : le compléter ou le défaire |
| Dans un changeset d'une seule instruction | Annulé, rejoué. | L'instruction est appliquée ou non : la précondition, s'il y en a une, décide juste. | Rien, sauf si une instruction sans précondition était déjà appliquée et échoue |
| Dans un changeset de plusieurs instructions **avec une précondition**, tué ou arrêté par une erreur SQL | Annulé, rejoué. | **Le démarrage s'arrête, à chaque démarrage, tant que personne n'intervient.** Sans cela, la précondition (« la table ne doit pas exister ») échouerait à cause de ce qui est déjà là, et le changeset serait enregistré sans sa fin : tables manquantes, aucune erreur. | Voir ci-dessous |

Un changeset déclaré `runInTransaction:false` est traité sous PostgreSQL comme sous MySQL / MariaDB. Avec `failOnError:false` (ou `liquibase.failOnError=false`), l'échec d'un changeset est accepté par son auteur : le run continue et rien n'arrête le démarrage suivant.

### Un changeset avec précondition arrêté en cours

Sous MySQL et MariaDB, avant la première instruction d'un changeset de plusieurs instructions dont les préconditions sont remplies, le run écrit une ligne dans la table `liquibase_started_changeset`, et la supprime dans la transaction qui valide les changements. La table est créée la première fois qu'elle est nécessaire. Un démarrage qui trouve une ligne restante s'arrête, HTTP 503, avec une ERROR sur le logger `lutece.init` qui nomme le changeset et son fichier. Libérer le verrou du changelog ne l'efface pas, changer d'image non plus.

Première installation : vider le schéma et redémarrer. Sinon :

1. Lire le nom du changeset dans l'ERROR, ou dans la table :

   ```sql
   SELECT changeset, started_at FROM liquibase_started_changeset WHERE resolved = 0;
   ```

2. Ouvrir son fichier SQL et le comparer avec la base : tables, colonnes, index, contraintes, données.
3. Soit compléter ce qui manque, soit défaire ce qui a été fait (le changeset est alors rejoué depuis sa première instruction). Si la base ne contient aucun de ses changements, il n'y a rien à défaire.
4. Le déclarer résolu, avec l'instruction de l'ERROR :

   ```sql
   UPDATE liquibase_started_changeset SET resolved = 1 WHERE digest = '<digest>';
   ```

5. Redémarrer. La précondition est réévaluée : si le changeset a été complété, il est enregistré en `MARK_RAN` ; s'il a été défait, il est exécuté. Un WARN dit lequel des deux a eu lieu : vérifier que c'est celui attendu. La ligne est supprimée à la fin du run.

Ne jamais déclarer un changeset résolu sans l'avoir complété ou défait : il serait enregistré sans sa fin, et seul le WARN en garderait la trace.

### Écrire des fichiers SQL qui ne s'arrêtent pas en cours

Un seul `CREATE`, `ALTER` ou `DROP` par changeset, chacun avec sa précondition : un tel changeset ne peut pas être appliqué à moitié. Mettre les données dans un changeset à part. Ne pas découper un changeset d'une version publiée : son empreinte et son identifiant sont déjà enregistrés dans les bases.

# Dialectes SQL : les règles de réécriture de build-config

Les fichiers SQL sont écrits pour MySQL / MariaDB. Quand le war contient `WEB-INF/classes/sql/build.properties` (les règles de `build-config`, tiré par `lutece-global-pom`), chaque fichier donné à liquibase est réécrit pour la base de la connexion avec ces règles (`regexp.postgresql.*`, `regexp.hsqldb.*`, appliquées par `SqlRegexpHelper` de `library-sql-utils`), les mêmes que celles de l'initialisation Ant de `build-config`. Liquibase calcule les checksums sur le texte réécrit : les checksums enregistrés sous PostgreSQL ou HSQLDB sont ceux des fichiers réécrits, et une règle n'est jamais modifiée pour un texte que des bases ont déjà joué (le test témoin `RewriteRulesWitnessTest` fige la sortie des règles sur les instructions qu'elles ont déjà réécrites). Pour la même raison, `ALTER TABLE ... MODIFY` (MySQL / MariaDB seulement) n'est réécrit ni pour HSQLDB ni pour PostgreSQL (sauf `MODIFY ... AUTO_INCREMENT` pour PostgreSQL, une instruction qui n'y a jamais tourné) : un changeset qui l'emploie est déclaré `dbms:mariadb,mysql` et reçoit des jumeaux `dbms:postgresql` et `dbms:hsqldb` dans le même fichier (l'attribut `dbms` n'entre pas dans la somme de contrôle).

Sous PostgreSQL, le run passe `standard_conforming_strings` et `escape_string_warning` à `off` pour sa session et les restaure à la fin : les chaînes sont lues comme par MySQL (une barre oblique inverse échappe le caractère suivant), comme le fait l'initialisation Ant avec `init_session_postgresql.sql`. En mode dry run, la sortie commence par les deux instructions `SET`.


# Ordre d'exécution : la directive d'en-tête runAfter

Les scripts du cœur passent en premier (création, initialisation et montée de version), puis les autres fichiers SQL dans l'ordre alphabétique des chemins : sans cela, les scripts de montée de version du cœur (`sql/upgrade/`) passeraient après `sql/plugins/`, et les scripts des plugins s'exécuteraient sur un schéma du cœur pas encore migré. Quand un plugin a besoin que ses scripts s'exécutent après ceux d'un autre plugin (typiquement pour insérer des lignes dans des tables créées par cet autre plugin), le contournement historique consistait à livrer le fichier SQL directement dans le répertoire de l'autre plugin. Cette pratique casse la résolution de version : l'inclusion du fichier est alors décidée par rapport à la version de l'autre plugin, jamais celle du propriétaire.

La directive d'en-tête `runAfter` remplace cette pratique. Elle se déclare dans le bloc de commentaires de tête (avant le premier changeset) de n'importe quel script du plugin :

```sql
--liquibase formatted sql
--lutece runAfter:genericattributes
--changeset forms:init_db_generic_attributes_forms.sql
INSERT INTO genatt_entry_type (id_type, title, ...) VALUES (1, 'Bouton radio', ...);
```

Tous les scripts du plugin déclarant (ici `forms`) sont alors ordonnés après tous les scripts du plugin cible (ici `genericattributes`), tout en restant physiquement dans le répertoire de leur propriétaire — la résolution de version reste donc correcte.

* La directive a une portée plugin : une seule déclaration dans un seul fichier suffit pour tout le plugin.
* Les directives se chaînent à n'importe quelle profondeur : si A déclare runAfter:B et B déclare runAfter:C, l'ordre résultant est C, puis B, puis A.
* Les directives invalides (cibles en conflit dans un même plugin, cible inconnue ou sans script, auto-référence, implication de core, cycles de dépendances) sont ignorées avec un log ERROR et le plugin garde sa position naturelle.

Les règles d'ordonnancement sont implémentées une seule fois, dans `library-sql-utils` (`RunAfterOrdering`, à partir de la version 2.1.0), et partagées avec l'initialisation de base de données par Ant de `build-config` (cible `all`, lancée par la configuration `maven-antrun-plugin` du `lutece-global-pom`) : une base créée par Ant, comme sur les builds d'intégration, reçoit les scripts dans le même ordre qu'une base créée par liquibase au démarrage. La cible `specific` d'un `ant` manuel n'applique pas la directive. Un fichier `prerun_db_*` n'est jamais lu pour y chercher une directive : elle se déclare dans un script ordinaire du plugin.


# Scripts pré-exécutés : le fichier réservé prerun_db

Certaines remises en état ponctuelles doivent être visibles de la résolution de versions du run liquibase principal, sans quoi elles ne servent à rien. Cas typique, un plugin renommé entre deux releases : son répertoire SQL change, donc sur un site existant le nouveau composant n'a pas de version au datastore — il est traité comme une installation neuve, ses scripts d'upgrade sont écartés, puis la version enregistrée saute à la release courante : les upgrades écartés ne seront plus jamais joués. Un script de migration n'y peut rien tant qu'il s'exécute dans l'update principal : les décisions d'inclusion sont déjà prises quand il tourne.

Un plugin peut livrer **un fichier SQL liquibase réservé par composant**, à un chemin fixe dérivé du nom du composant :

```
sql/plugins/<plugin>/plugin/prerun_db_<plugin>.sql
sql/plugins/<plugin>/modules/<module>/plugin/prerun_db_<plugin>-<module>.sql
```

Tous les fichiers `prerun_db_*` sont exécutés dans un update liquibase préliminaire, avant la construction et le filtrage du changelog principal, et sont exclus de ce dernier. Un fichier « liquibase formatted sql » pouvant contenir plusieurs changesets, ce fichier est le mini-changelog de pré-exécution du composant : chaque release qui a besoin d'une remise en état ajoute un changeset au même fichier. Les changesets sont enregistrés dans `DATABASECHANGELOG`, exécutés une seule fois, avec preconditions et `validCheckSum`.

Exemple — après le renommage d'un plugin `oldname` en `newname`, `sql/plugins/newname/plugin/prerun_db_newname.sql` :

```sql
-- liquibase formatted sql
-- changeset newname:prerun-rename-oldname
-- preconditions onFail:MARK_RAN onError:MARK_RAN
-- precondition-sql-check expectedResult:1 SELECT COUNT(DISTINCT 1) FROM DATABASECHANGELOG WHERE FILENAME LIKE 'sql/plugins/oldname/%'
UPDATE core_datastore SET entity_key = REPLACE(entity_key,'core.plugins.status.oldname.','core.plugins.status.newname.') WHERE entity_key LIKE '%core.plugins.status.oldname.%';
UPDATE DATABASECHANGELOG SET FILENAME = REPLACE(FILENAME,'oldname','newname') WHERE FILENAME LIKE 'sql/plugins/oldname/%';
```

La réécriture de `DATABASECHANGELOG` remplace aussi le nom du plugin dans les noms de fichiers (`create_db_oldname.sql`, `update_db_oldname-…`) : une ligne qui garde l'ancien nom de fichier ne correspond pas au nouveau script, qui est alors rejoué, par exemple un script de mise à jour de la version snapshot installée. Le script prerun est obligatoire lors d'un renommage : un plugin renommé livré sans lui n'a pas de version enregistrée sous son nouveau nom et est installé comme un nouveau plugin, scripts de création inclus, et ses scripts de mise à jour jusqu'à la version déclarée sont enregistrés comme exécutés sans être joués, donc leurs changements ne sont jamais appliqués.


La version installée survit alors au renommage : le run principal la voit et inclut les bons scripts d'upgrade, et les changesets déjà exécutés gardent leur identité sous les nouveaux chemins.

Règles d'écriture :

* Protéger chaque changeset par des preconditions retombant en `MARK_RAN` à la fois `onFail` et `onError` : le fichier s'exécute sur tout état de base, y compris une base vide à la première installation, où la requête de precondition elle-même peut échouer.
* Ne jamais modifier le corps d'un changeset exécuté sans déclarer `validCheckSum:`.
* Une remise en état déjà exécutée sous un autre chemin sur des sites existants doit, en rejoignant le fichier réservé, déclarer son identité d'origine avec `logicalFilePath:` sur sa ligne changeset.
* L'ordre d'exécution entre fichiers `prerun_db_*` est alphabétique ; `runAfter` ne s'applique pas au run préliminaire, qui est aussi sauté en mode migration.
* Un fichier `prerun_db_*` à un emplacement inattendu, mal nommé, ou d'un composant non déclaré est un défaut de packaging, signalé comme un composant non résolu (démarrage refusé avec `liquibase.safeRun=true`).


# Scripts de mise à jour d'une version snapshot ou instable

Par défaut un script de mise à jour s'exécute quand sa version cible est supérieure à la version installée dans le datastore (`core.plugins.status.<plugin>.version`, `core.theme.status.<thème>.version`). Avec `liquibase.accept.snapshot.versions=true` (resp. `liquibase.accept.unstable.versions=true`), quand la version installée est une snapshot (resp. alpha, beta, rc), les scripts de mise à jour dont la cible est égale à la version installée sont aussi donnés à liquibase, qui n'exécute que les changesets absents de `DATABASECHANGELOG`. Un changeset ou un script de mise à jour ajouté pendant le développement de 1.1.0-SNAPSHOT s'exécute ainsi une fois sur les bases déjà en 1.1.0-SNAPSHOT.

Cela n'a lieu que si `DATABASECHANGELOG` connaît les scripts de mise à jour que le schéma contient déjà :

* le dernier script exécuté pour le composant est un script de mise à jour (`lastRunScriptType=update`) ;
* ou le run a enregistré la version du composant alors qu'aucune n'était enregistrée (installation, nouveau plugin, run interrompu avant l'enregistrement des versions ; pour le core, seulement si `DATABASECHANGELOG` contient son script de création), ou le plugin prend en charge une base existante (première exécution de liquibase, mode migration) dont le datastore enregistre déjà une version du composant, la synchronisation s'arrêtant alors à cette version (et `upgradesSynced` n'étant posé que si elle atteint la version déclarée) : les scripts de mise à jour dont la cible est inférieure ou égale à la version déclarée sont alors marqués exécutés dans `DATABASECHANGELOG` sans être joués (changelog sync de liquibase, écrit dans la sortie en mode simulation), et la clé `core.plugins.status.<plugin>.upgradesSynced` (`core.themes.status.<thème>.upgradesSynced`) passe à true. Les scripts de création sont supposés contenir toutes les mises à jour jusqu'à la version déclarée : un script de mise à jour qu'ils ne reflètent pas est enregistré, jamais appliqué. Une base prise en charge sans aucune version enregistrée, comme une base v7 (un core v7 n'en enregistre aucune), n'est pas synchronisée du tout : les scripts de mise à jour v7 → v8 restent exécutables quand la procédure de reprise remet les versions en arrière.

Une base créée en version snapshot par une version antérieure de ce plugin n'a ni l'un ni l'autre : les scripts de mise à jour de sa version installée ne sont pas donnés à liquibase, comme avant (LUT-32093 : les rejouer sur un schéma créé dans cette version les appliquerait deux fois). Ils sont signalés à chaque démarrage par une ligne WARN par composant (« … update file(s) of <composant> <version> target its installed version … NOT included »). Procédure pour une telle base, une seule fois :

1. démarrer normalement et lire les lignes WARN ;
2. appliquer à la main les changesets des fichiers listés qui manquent au schéma ;
3. démarrer une fois avec `liquibase.migration.mode=true` : tous les scripts de mise à jour jusqu'aux versions déclarées sont enregistrés comme exécutés sans être joués, et `upgradesSynced` est posé. `upgradesSynced` n'est posé que si la version enregistrée dans le datastore atteint la version que déclare le war : faire ce démarrage avec le war de la version installée. Avec un war plus récent, les scripts de mise à jour entre les deux versions ne sont ni joués ni enregistrés, et `upgradesSynced` reste absent ;
4. remettre `liquibase.migration.mode` à `false`.

Un changeset ajouté ensuite s'exécute une fois. Ne jamais faire l'étape 3 avant les étapes 1 et 2 : les changements absents du schéma seraient enregistrés comme exécutés et jamais appliqués. Les scripts `prerun_db` ne sont pas exécutés pendant le démarrage en mode migration (l'étape 1 les exécute). Un composant d'une telle base dont `lastRunScriptType` vaut déjà `update` (un script de cible supérieure à la version installée a été exécuté) reçoit au démarrage suivant tous les scripts de mise à jour de sa version installée, y compris ceux que son script de création contient déjà : les vérifier avant le déploiement, ou appliquer d'abord la procédure ci-dessus.

Mises en garde pour la reprise d'une base v7 et pour la procédure ci-dessus :

* MySQL / MariaDB : l'initialisation Ant de Lutece 7 (`init_session_mysql.sql` de build-config 2.x : `SET default_storage_engine = MyISAM`) a créé toutes les tables en MyISAM. Les scripts de mise à jour v8 échouent sur elles : une nouvelle table InnoDB ne peut pas référencer une table MyISAM (errno 150, `Foreign key constraint is incorrectly formed`), une clé unique de plus de 1000 octets est refusée. Étape 0 de la reprise, avant le premier démarrage v8, application arrêtée et base sauvegardée : le DBA les convertit en InnoDB avec les instructions listées par `` SELECT CONCAT('ALTER TABLE `', table_name, '` ENGINE=InnoDB;') FROM information_schema.tables WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE' AND engine = 'MyISAM' `` (chacune réécrit sa table : compter le temps sur une grosse base). La conversion elle-même peut échouer sur une table (ancien index FULLTEXT, clé trop longue pour InnoDB, colonne AUTO_INCREMENT qui n'est pas la première colonne d'une clé) : le DBA corrige cette table à la main et rejoue son instruction ; rien n'est converti automatiquement. Un démarrage de reprise (première exécution de liquibase, mode migration) dont le schéma contient une table de base MyISAM (toute table du schéma, quel que soit son préfixe) s'arrête avant toute écriture (ni `DATABASECHANGELOG`, ni table de verrou, ni clé du datastore), comme l'arrête un changeset en échec, avec un message qui donne le nombre de tables, les premières et la requête ci-dessus ; un redémarrage s'arrête de nouveau tant que les tables ne sont pas converties. `liquibase.accept.myisam.tables=true` laisse ce démarrage continuer, avec un WARN à chaque démarrage où elle sert : elle ne rend pas la reprise possible, elle déplace seulement l'échec vers le premier script de mise à jour qui ajoute une clé étrangère ou une longue clé unique à une table MyISAM. Hors reprise (site déjà en v8), les tables MyISAM donnent seulement un WARN. Sur une base vide, un serveur dont le `default_storage_engine` est MyISAM donne un WARN : toutes les tables de l'installation seraient créées avec lui. PostgreSQL et HSQLDB ne sont pas contrôlés ;
* les démarrages en mode migration sont sans risque, un seul comme plusieurs à la suite (pod redémarré pendant ce démarrage, sonde de vivacité, second réplica) : les versions qu'un démarrage en mode migration enregistre sont revues par le démarrage suivant, et dans ce même démarrage quand le core relance l'initialisation de l'application après un échec (AppInitListener.initializedServiceFallback : le mode migration laisse le schéma tel quel, un plugin peut ne pas s'y charger). Un démarrage en mode migration qui enregistre la version d'un composant qui n'en avait pas l'enregistre aussi sous `core.plugins.status.<plugin>.migrationModeVersion` (`core.themes.status.<thème>.…` pour un thème), et un démarrage en mode migration ne synchronise pas un composant dont la version enregistrée est encore celle-là (sans cette garde, comme en 2.0.3-beta-01, un seul démarrage en mode migration marquait tous les scripts de mise à jour comme exécutés, ceux du core v7 → v8 compris). Les scripts v7 → v8 du core restent donc exécutables à l'étape suivante. Le WARN qui le signale indique si la version a été enregistrée par un démarrage précédent ou par une exécution antérieure du même démarrage. Une version posée à la main ensuite (étape takeover-1) en diffère et est synchronisée jusqu'à la version enregistrée, comme avant ;
* en mode migration, une version enregistrée que `PluginVersion` ne sait pas lire (par exemple `4.0.2-beta-03-SNAPSHOT`) arrête le démarrage avec le message qui nomme le composant et la version ;
* le core n'est synchronisé sans version enregistrée que si `DATABASECHANGELOG` contient son script de création (`create_db_lutece_core.sql`). Un plugin sans version enregistrée sur une base où liquibase a déjà tourné prend toujours le chemin du nouveau plugin : ses scripts de création sont inclus et ses scripts de mise à jour enregistrés comme exécutés jusqu'à la version déclarée. C'est pourquoi la procédure de reprise enregistre d'abord les versions des plugins.

De X-SNAPSHOT à la release X : au premier démarrage de la release, la version installée est encore X-SNAPSHOT, donc les scripts de X ajoutés depuis le dernier démarrage en snapshot s'exécutent une fois (propriétés à true). Une fois la release installée, aucun script de sa version ne s'exécute plus.

Un script de mise à jour dont la version cible dépasse la version que déclare son composant (par exemple `update_db_blog_4.0.1-4.0.2.sql` livré par une 4.0.1-beta-02) est un défaut de packaging : la décision d'inclusion ne change pas, mais un tel fichier est inclus à chaque démarrage tant que la version installée n'atteint pas sa cible, et un changeset non gardé qu'il contient échoue dès le deuxième démarrage d'une installation neuve. Chaque démarrage le signale par un WARN qui nomme le fichier, le composant, la version cible et la version déclarée. Nommer un script de mise à jour d'après la version qui le livre.

Règle d'écriture : ajouter un changeset, ne jamais modifier un changeset exécuté. Dès qu'un changeset est dans `DATABASECHANGELOG`, exécuté ou marqué exécuté, liquibase valide sa somme de contrôle chaque fois que son fichier lui est donné, et modifier son corps sur place arrête le démarrage (erreur de checksum). Pour changer un script de la snapshot en cours, ajouter un changeset au fichier ou un nouveau fichier de mise à jour.


[Maven documentation and reports](https://dev.lutece.paris.fr/plugins/plugin-liquibase/)



 *generated by [xdoc2md](https://github.com/lutece-platform/tools-maven-xdoc2md-plugin) - do not edit directly.*